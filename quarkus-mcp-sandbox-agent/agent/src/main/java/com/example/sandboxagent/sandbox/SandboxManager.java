package com.example.sandboxagent.sandbox;

import com.example.sandboxagent.sandbox.KagentSandboxes.Output;
import com.example.sandboxagent.sandbox.KagentSandboxes.ProcessInfo;
import com.example.sandboxagent.sandbox.KagentSandboxes.SandboxInfo;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import org.jboss.logging.Logger;

/**
 * Gives each chat session its own sandbox and manages that sandbox's life through kagent's MCP
 * server. A sandbox is a kagent {@code Sandbox}, made from a {@code SandboxTemplate}. Its life, as
 * this class drives it:
 *
 * <ol>
 *   <li><b>create</b> the first time a session runs something. kagent starts the sandbox ready;
 *   <li><b>run</b>: write the code to a file, start a process, wait for it to exit, read its output;
 *   <li><b>suspend</b> when the session goes quiet. The worker is freed and the files in
 *       {@code /data/workspace} are kept;
 *   <li><b>resume</b> on the next message, if it was suspended;
 *   <li><b>delete</b> when the session stays quiet for long, so abandoned sandboxes do not pile up.
 * </ol>
 *
 * <p>The sandbox name derives from the session id, so after an agent restart the session finds its
 * sandbox again by name. kagent expires a sandbox after its TTL however busy it is. When that
 * happens the session gets a new one, and the model is told its files are gone.
 */
@ApplicationScoped
public class SandboxManager {

    private static final Logger LOG = Logger.getLogger(SandboxManager.class);

    @Inject
    SandboxConfig config;

    @Inject
    KagentSandboxes kagent;

    private final ConcurrentMap<String, Sandbox> sandboxes = new ConcurrentHashMap<>();

    /** One session's sandbox. The lock serializes lifecycle changes and runs, and the reaper skips a locked one. */
    private static final class Sandbox {
        final String session;
        final String name;
        final ReentrantLock lock = new ReentrantLock();
        volatile Instant lastUsed = Instant.now();
        volatile boolean suspended;
        /** The kagent sandbox id. Null until the sandbox exists. */
        String id;
        /** Kept from the first create call until the sandbox is seen ready, so a retried create finds the same sandbox. */
        String requestId;
        long runs;

        Sandbox(String session, String name) {
            this.session = session;
            this.name = name;
        }
    }

    /** What the REST API shows for a sandbox. */
    public record SandboxView(String session, String id, String state, String operation, String expiresAt,
            long idleSeconds) {}

    // ------------------------------------------------------------------ lifecycle

    void onStart(@Observes StartupEvent event) {
        try {
            List<String> missing = kagent.missingTools();
            if (!missing.isEmpty()) {
                LOG.warnf("kagent's MCP server does not offer these sandbox tools: %s. Check that sandboxes are"
                        + " enabled (config.sandboxes.guestImage) and that this is kagent 1.1.0 or later.", missing);
            }
            String prefix = config.namePrefix() + "-";
            // Oldest first, so when two sandboxes share a name the one that expires last wins.
            List<SandboxInfo> existing = kagent.list().stream()
                    .filter(s -> s.name().startsWith(prefix) && !s.gone())
                    .sorted(Comparator.comparing(SandboxInfo::expiresAt))
                    .toList();
            for (SandboxInfo info : existing) {
                Sandbox sb = sandboxFor(info.name().substring(prefix.length()));
                sb.id = info.id();
                sb.suspended = info.state().equals("SUSPENDED");
            }
            LOG.infof("adopted %d existing sandbox(es) from kagent", sandboxes.size());
        } catch (RuntimeException e) {
            // Start anyway, so the problem shows up as a clear error on first use.
            LOG.warnf("could not list sandboxes at startup: %s", e.getMessage());
        }
    }

    void onStop(@Observes ShutdownEvent event) {
        if (!config.suspendOnShutdown()) {
            return;
        }
        for (Sandbox sb : sandboxes.values()) {
            sb.lock.lock();
            try {
                if (sb.id != null && !sb.suspended) {
                    LOG.infof("suspending %s before shutdown", sb.name);
                    suspendSandbox(sb);
                }
            } catch (RuntimeException e) {
                LOG.warnf("could not suspend %s on shutdown: %s", sb.name, e.getMessage());
            } finally {
                sb.lock.unlock();
            }
        }
    }

    /** Suspends sandboxes that went quiet and deletes ones that were abandoned. */
    @Scheduled(every = "${sandbox.reap-interval}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void reap() {
        for (Sandbox sb : sandboxes.values()) {
            if (!sb.lock.tryLock()) {
                continue; // in use right now
            }
            try {
                Duration idle = Duration.between(sb.lastUsed, Instant.now());
                if (idle.compareTo(config.idleDelete()) >= 0) {
                    LOG.infof("deleting %s, idle for %ds", sb.name, idle.toSeconds());
                    deleteSandbox(sb);
                } else if (sb.id != null && !sb.suspended && idle.compareTo(config.idleSuspend()) >= 0) {
                    LOG.infof("suspending %s, idle for %ds", sb.name, idle.toSeconds());
                    suspendSandbox(sb);
                }
            } catch (RuntimeException e) {
                LOG.warnf("reaper could not manage %s: %s", sb.name, e.getMessage());
            } finally {
                sb.lock.unlock();
            }
        }
    }

    // ------------------------------------------------------------------ operations

    /** Runs code in the session's sandbox, creating and resuming it as needed. */
    public ExecResult exec(String sessionId, String language, String code) {
        Sandbox sb = sandboxFor(sessionId);
        sb.lock.lock();
        try {
            String notice = ensureUsable(sb);
            long started = System.nanoTime();
            List<String> command;
            if (language.equals("python")) {
                // A file, not "python3 -c", so a traceback names a line of the code the model wrote.
                String path = ".runs/run-%04d.py".formatted(++sb.runs);
                kagent.writeFile(sb.id, path, code.getBytes(StandardCharsets.UTF_8));
                command = List.of("python3", path);
            } else {
                command = List.of("sh", "-c", code);
            }
            return runProcess(sb, command, notice, started);
        } finally {
            sb.lastUsed = Instant.now();
            sb.lock.unlock();
        }
    }

    /** Writes a text file in the session's sandbox. Returns what the model should be told. */
    public String writeFile(String sessionId, String path, String content) {
        Sandbox sb = sandboxFor(sessionId);
        sb.lock.lock();
        try {
            String notice = ensureUsable(sb);
            long written = kagent.writeFile(sb.id, path, content.getBytes(StandardCharsets.UTF_8));
            return (notice == null ? "" : "note: " + notice + "\n") + "wrote " + written + " bytes to " + path;
        } finally {
            sb.lastUsed = Instant.now();
            sb.lock.unlock();
        }
    }

    /** Reads a text file from the session's sandbox, as numbered lines. */
    public String readFile(String sessionId, String path, int offset, int limit) {
        Sandbox sb = sandboxFor(sessionId);
        sb.lock.lock();
        try {
            String notice = ensureUsable(sb);
            return (notice == null ? "" : "note: " + notice + "\n") + kagent.readFile(sb.id, path, offset, limit);
        } finally {
            sb.lastUsed = Instant.now();
            sb.lock.unlock();
        }
    }

    public SandboxView suspend(String sessionId) {
        Sandbox sb = sandboxFor(sessionId);
        sb.lock.lock();
        try {
            if (sb.id == null) {
                throw new KagentException("Session " + sessionId + " has no sandbox yet");
            }
            suspendSandbox(sb);
            return view(sb, kagent.get(sb.id));
        } finally {
            sb.lock.unlock();
        }
    }

    public SandboxView resume(String sessionId) {
        Sandbox sb = sandboxFor(sessionId);
        sb.lock.lock();
        try {
            ensureUsable(sb);
            sb.lastUsed = Instant.now();
            return view(sb, kagent.get(sb.id));
        } finally {
            sb.lock.unlock();
        }
    }

    /** Deletes the session's sandbox and its files. */
    public void destroy(String sessionId) {
        Sandbox sb = sandboxFor(sessionId);
        sb.lock.lock();
        try {
            deleteSandbox(sb);
        } finally {
            sb.lock.unlock();
        }
    }

    /** The session's sandbox as kagent sees it, or null if it has none. Does not create one. */
    public SandboxView describe(String sessionId) {
        Sandbox sb = sandboxes.get(sessionId);
        if (sb == null || sb.id == null) {
            return null;
        }
        try {
            return view(sb, kagent.get(sb.id));
        } catch (KagentException e) {
            if (isNotFound(e)) {
                return null;
            }
            throw e;
        }
    }

    /** Every sandbox of this agent, straight from kagent. */
    public List<SandboxView> list() {
        String prefix = config.namePrefix() + "-";
        return kagent.list().stream()
                .filter(s -> s.name().startsWith(prefix))
                .map(s -> view(sandboxes.get(s.name().substring(prefix.length())), s))
                .toList();
    }

    // -------------------------------------------------------------------- internals

    private Sandbox sandboxFor(String sessionId) {
        return sandboxes.computeIfAbsent(sessionId, s -> new Sandbox(s, config.namePrefix() + "-" + s));
    }

    private SandboxView view(Sandbox sb, SandboxInfo info) {
        long idle = sb == null ? 0 : Duration.between(sb.lastUsed, Instant.now()).toSeconds();
        String session = sb == null ? info.name().substring(config.namePrefix().length() + 1) : sb.session;
        return new SandboxView(session, info.id(), info.state(), info.operation(), info.expiresAt(), idle);
    }

    /**
     * Brings the session's sandbox to READY, creating it first if needed. Caller holds the lock.
     * Returns a note for the model when the sandbox it had is gone, or null.
     *
     * <p>kagent runs a lifecycle call once and leaves it pending if it fails. The documented
     * contract is to repeat the same call, so this loops: it looks at the state and repeats the call
     * that moves it forward, until the sandbox is usable or {@code readyTimeout} passes.
     */
    private String ensureUsable(Sandbox sb) {
        Instant deadline = Instant.now().plus(config.readyTimeout());
        long started = System.nanoTime();
        String notice = null;
        String action = null;
        String lastError = null;

        while (Instant.now().isBefore(deadline)) {
            try {
                if (sb.id == null) {
                    createSandbox(sb);
                    action = "created";
                }
                SandboxInfo info = kagent.get(sb.id);
                if (info.usable()) {
                    sb.requestId = null;
                    sb.suspended = false;
                    if (action != null) {
                        LOG.infof("sandbox %s %s in %d ms", sb.name, action, (System.nanoTime() - started) / 1_000_000);
                    }
                    return notice;
                }
                if (info.gone()) {
                    LOG.warnf("sandbox %s is %s; creating a new one", sb.name, info.state());
                    forget(sb);
                    notice = REPLACED;
                    continue;
                }
                if (info.state().equals("CREATING") || info.operation().equals("CREATE")) {
                    createSandbox(sb); // same request id, same sandbox: this continues the create
                } else if (info.state().equals("SUSPENDED") || info.operation().equals("SUSPEND")
                        || info.operation().equals("RESUME")) {
                    kagent.resume(sb.id);
                    action = "resumed";
                } else {
                    Thread.sleep(300);
                }
            } catch (KagentException e) {
                if (isNotFound(e) && sb.id != null) {
                    LOG.warnf("sandbox %s is gone (%s); creating a new one", sb.name, e.getMessage());
                    forget(sb);
                    notice = REPLACED;
                    continue;
                }
                lastError = e.getMessage();
                sleep(500); // for example ABORTED while another attempt finishes
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new KagentException("Interrupted while waiting for sandbox " + sb.name, e);
            }
        }
        throw new KagentException("Sandbox " + sb.name + " was not ready after " + config.readyTimeout()
                + (lastError == null ? "" : ". The last error was: " + lastError));
    }

    private static final String REPLACED = "The sandbox this session had has expired or was deleted, so this is a new,"
            + " empty sandbox. Files and results from earlier calls are gone.";

    private void createSandbox(Sandbox sb) {
        if (sb.requestId == null) {
            sb.requestId = UUID.randomUUID().toString();
        }
        SandboxInfo info = kagent.create(config.namespace(), config.template(), sb.requestId, sb.name,
                config.ttl().toSeconds());
        sb.id = info.id();
        sb.runs = 0;
        LOG.infof("created sandbox %s (%s) from template %s/%s, expires %s", sb.name, sb.id, config.namespace(),
                config.template(), info.expiresAt());
    }

    private void forget(Sandbox sb) {
        sb.id = null;
        sb.requestId = null;
        sb.suspended = false;
    }

    /** Starts the command, waits for it to exit, and collects its output. Caller holds the lock. */
    private ExecResult runProcess(Sandbox sb, List<String> command, String notice, long startedNanos) {
        String processId = kagent.startProcess(sb.id, command);
        Instant deadline = Instant.now().plus(config.execTimeout());
        boolean timedOut = false;
        ProcessInfo process;
        long delay = 50;
        while (true) {
            process = kagent.process(sb.id, processId);
            if (process.exited()) {
                break;
            }
            if (Instant.now().isAfter(deadline)) {
                // Not a retry: the command ran, it just did not finish. Kill it so it stops using the worker.
                timedOut = true;
                kagent.kill(sb.id, processId);
                process = awaitExit(sb, processId);
                break;
            }
            sleep(delay);
            delay = Math.min(delay * 2, 500);
        }

        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        long outOffset = 0;
        long errOffset = 0;
        Output out;
        do {
            // Output stays readable after the process exits. Truncated means there is more to read.
            out = kagent.outputs(sb.id, processId, outOffset, errOffset);
            stdout.append(out.stdout());
            stderr.append(out.stderr());
            outOffset = out.stdoutOffset();
            errOffset = out.stderrOffset();
        } while (out.truncated());

        int exit = process.exitCode() == null ? -1 : process.exitCode();
        long millis = (System.nanoTime() - startedNanos) / 1_000_000;
        LOG.infof("[%s] exit=%d in %d ms", sb.session, exit, millis);
        return new ExecResult(stdout.toString(), stderr.toString(), exit, millis, timedOut, notice);
    }

    /** After a kill, waits a few seconds for the process to be reaped. */
    private ProcessInfo awaitExit(Sandbox sb, String processId) {
        ProcessInfo process = kagent.process(sb.id, processId);
        for (int i = 0; i < 20 && !process.exited(); i++) {
            sleep(250);
            process = kagent.process(sb.id, processId);
        }
        return process;
    }

    private void suspendSandbox(Sandbox sb) {
        long started = System.nanoTime();
        SandboxInfo info = kagent.get(sb.id);
        if (info.state().equals("READY")) {
            kagent.suspend(sb.id);
            LOG.infof("sandbox %s suspended in %d ms", sb.name, (System.nanoTime() - started) / 1_000_000);
        }
        sb.suspended = true;
    }

    private void deleteSandbox(Sandbox sb) {
        if (sb.id != null) {
            try {
                kagent.delete(sb.id);
            } catch (KagentException e) {
                if (!isNotFound(e)) {
                    throw e;
                }
            }
            LOG.infof("deleted sandbox %s", sb.name);
        }
        sandboxes.remove(sb.session);
    }

    /** kagent reports a missing or expired sandbox in the text of the tool error. */
    static boolean isNotFound(KagentException e) {
        String message = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        return message.contains("not found");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new KagentException("Interrupted", e);
        }
    }
}

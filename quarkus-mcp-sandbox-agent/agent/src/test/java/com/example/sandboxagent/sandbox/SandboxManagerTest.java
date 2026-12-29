package com.example.sandboxagent.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.sandboxagent.sandbox.KagentSandboxes.Output;
import com.example.sandboxagent.sandbox.KagentSandboxes.ProcessInfo;
import com.example.sandboxagent.sandbox.KagentSandboxes.SandboxInfo;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The lifecycle rules of {@link SandboxManager}, against a fake kagent. */
class SandboxManagerTest {

    /** A kagent that keeps one sandbox in memory and records what it is asked to do. */
    static class FakeKagent extends KagentSandboxes {
        final List<String> calls = new ArrayList<>();
        String state = "READY";
        String operation = "NONE";
        int polls;
        int exitCode;
        String stdout = "";
        String stderr = "";
        int created;
        String lastRequestId;
        byte[] lastWrite;
        String lastWritePath;
        List<String> lastCommand;
        /** How many get_process calls say RUNNING before EXITED. */
        int runningPolls;

        SandboxInfo info() {
            return new SandboxInfo("id-" + created, "qsa-demo", state, operation, "2026-01-01T00:00:00Z");
        }

        @Override
        public SandboxInfo create(String namespace, String template, String requestId, String name, long ttl) {
            calls.add("create");
            lastRequestId = requestId;
            created++;
            state = "READY";
            operation = "NONE";
            return info();
        }

        @Override
        public SandboxInfo get(String id) {
            calls.add("get");
            return info();
        }

        @Override
        public SandboxInfo resume(String id) {
            calls.add("resume");
            state = "READY";
            operation = "NONE";
            return info();
        }

        @Override
        public SandboxInfo suspend(String id) {
            calls.add("suspend");
            state = "SUSPENDED";
            return info();
        }

        @Override
        public SandboxInfo delete(String id) {
            calls.add("delete");
            state = "DELETED";
            return info();
        }

        @Override
        public List<SandboxInfo> list() {
            return List.of();
        }

        @Override
        public long writeFile(String id, String path, byte[] data) {
            calls.add("write");
            lastWritePath = path;
            lastWrite = data;
            return data.length;
        }

        @Override
        public String startProcess(String id, List<String> command) {
            calls.add("start");
            lastCommand = command;
            return "proc-1";
        }

        @Override
        public ProcessInfo process(String id, String processId) {
            calls.add("process");
            return polls++ < runningPolls ? new ProcessInfo("RUNNING", null) : new ProcessInfo("EXITED", exitCode);
        }

        @Override
        public void kill(String id, String processId) {
            calls.add("kill");
            runningPolls = 0;
            exitCode = 137;
        }

        @Override
        public Output outputs(String id, String processId, long so, long se) {
            calls.add("outputs");
            return new Output(stdout, stderr, stdout.length(), stderr.length(), false);
        }
    }

    FakeKagent kagent;
    SandboxManager manager;

    @BeforeEach
    void setUp() {
        kagent = new FakeKagent();
        manager = new SandboxManager();
        manager.kagent = kagent;
        manager.config = new SandboxConfig() {
            public String namespace() { return "kagent"; }
            public String template() { return "python-data"; }
            public String namePrefix() { return "qsa"; }
            public Duration ttl() { return Duration.ofHours(1); }
            public Duration idleSuspend() { return Duration.ofSeconds(60); }
            public Duration idleDelete() { return Duration.ofMinutes(30); }
            public Duration reapInterval() { return Duration.ofSeconds(15); }
            public boolean suspendOnShutdown() { return true; }
            public Duration readyTimeout() { return Duration.ofSeconds(3); }
            public Duration execTimeout() { return Duration.ofSeconds(2); }
        };
    }

    @Test
    void firstRunCreatesTheSandboxThenRunsPythonFromAFile() {
        kagent.stdout = "42\n";

        ExecResult result = manager.exec("demo", "python", "print(42)");

        assertEquals(1, kagent.created);
        assertNotNull(kagent.lastRequestId);
        assertEquals(".runs/run-0001.py", kagent.lastWritePath);
        assertEquals("print(42)", new String(kagent.lastWrite, StandardCharsets.UTF_8));
        assertEquals(List.of("python3", ".runs/run-0001.py"), kagent.lastCommand);
        assertEquals("42\n", result.stdout());
        assertEquals(0, result.exitCode());
        assertNull(result.notice());
    }

    @Test
    void shellRunsThroughShDashC() {
        manager.exec("demo", "shell", "ls | wc -l");
        assertEquals(List.of("sh", "-c", "ls | wc -l"), kagent.lastCommand);
    }

    @Test
    void aSecondRunReusesTheSandbox() {
        manager.exec("demo", "python", "1");
        manager.exec("demo", "python", "2");
        assertEquals(1, kagent.created);
        assertEquals(".runs/run-0002.py", kagent.lastWritePath);
    }

    @Test
    void aSuspendedSandboxIsResumedBeforeTheRun() {
        manager.exec("demo", "python", "1");
        manager.suspend("demo");
        kagent.calls.clear();

        manager.exec("demo", "python", "2");

        assertTrue(kagent.calls.indexOf("resume") >= 0);
        assertTrue(kagent.calls.indexOf("resume") < kagent.calls.indexOf("start"));
        assertEquals(1, kagent.created);
    }

    @Test
    void aDeletedSandboxIsReplacedAndTheModelIsTold() {
        manager.exec("demo", "python", "1");
        String firstRequest = kagent.lastRequestId;
        kagent.state = "DELETED";

        ExecResult result = manager.exec("demo", "python", "2");

        assertEquals(2, kagent.created);
        assertNotEquals(firstRequest, kagent.lastRequestId, "a deleted sandbox cannot be recreated with the old request id");
        assertNotNull(result.notice());
        assertTrue(result.notice().contains("new, empty sandbox"));
        assertEquals(".runs/run-0001.py", kagent.lastWritePath, "the run counter starts again in the new sandbox");
    }

    @Test
    void pendingLifecycleWorkIsContinuedNotWaitedOn() {
        manager.exec("demo", "python", "1");
        // A suspend that failed part way: READY, but the operation is still pending.
        kagent.operation = "SUSPEND";
        kagent.calls.clear();

        manager.exec("demo", "python", "2");

        // kagent's rule: repeat the mutation to advance it. Resume supersedes the pending suspend.
        assertTrue(kagent.calls.contains("resume"));
        assertEquals("NONE", kagent.operation);
        assertEquals(1, kagent.created);
    }

    @Test
    void aCommandThatRunsTooLongIsKilled() {
        kagent.runningPolls = Integer.MAX_VALUE;

        ExecResult result = manager.exec("demo", "shell", "sleep 999");

        assertTrue(result.timedOut());
        assertTrue(kagent.calls.contains("kill"));
        assertEquals(137, result.exitCode());
    }

    @Test
    void aFailingRunReportsItsExitCodeAndStderr() {
        kagent.exitCode = 1;
        kagent.stderr = "Traceback...\nValueError: boom\n";

        ExecResult result = manager.exec("demo", "python", "raise ValueError('boom')");

        assertEquals(1, result.exitCode());
        assertTrue(result.forModel(1000).contains("ValueError: boom"));
    }

    @Test
    void suspendBeforeAnySandboxExistsIsAnError() {
        assertThrows(KagentException.class, () -> manager.suspend("nobody"));
    }

    @Test
    void destroyDeletesTheSandboxAndForgetsIt() {
        manager.exec("demo", "python", "1");
        manager.destroy("demo");
        assertTrue(kagent.calls.contains("delete"));
        assertNull(manager.describe("demo"));
    }
}

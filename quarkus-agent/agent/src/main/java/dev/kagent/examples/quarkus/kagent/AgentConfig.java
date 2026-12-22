package dev.kagent.examples.quarkus.kagent;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Optional;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.kagent.examples.quarkus.kagent.proto.BootstrapBundle;
import dev.kagent.examples.quarkus.kagent.proto.BootstrapServiceGetBootstrapConfigRequest;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The configuration kagent compiled from the AgentTemplate, as far as this agent uses it.
 *
 * <p>kagent builds an immutable <em>bundle</em> for every Agent revision. The bundle holds the
 * agent configuration (system prompt, model, tools) and the agent card. The actor does not get the
 * bundle in its environment. It gets a small descriptor and fetches the bundle itself:
 * <ol>
 *   <li>Read {@code KAGENT_BOOTSTRAP_JSON}: controller URL, revision, and the bundle's SHA-256.</li>
 *   <li>If {@code /data/kagent/bootstrap/bundle.pb} exists, use it. A resumed actor never asks again.</li>
 *   <li>Otherwise call {@code BootstrapService/GetBootstrapConfig} on the controller.</li>
 *   <li>Check the revision and digest against the descriptor, then save the bundle to {@code /data}.</li>
 * </ol>
 * This agent reads one field, {@code agent.instruction}, which is the AgentTemplate's {@code systemPrompt}.
 * The bundle also holds the model ({@code agent.model}) and the tools. This agent leaves them to its own
 * configuration.
 * An agent that skips the bundle still runs. kagent then treats it as opaque.
 */
@ApplicationScoped
public class AgentConfig {

    private static final Logger LOG = Logger.getLogger(AgentConfig.class);
    private static final int FORMAT_VERSION = 1;

    private final KagentRuntime runtime;
    private final ControllerClient controller;
    private final ObjectMapper json;
    private final Path bundleFile;
    private volatile boolean loaded;
    private volatile String instruction;

    AgentConfig(KagentRuntime runtime, ControllerClient controller, ObjectMapper json,
            @ConfigProperty(name = "agent.data-dir") String dataDir) {
        this.runtime = runtime;
        this.controller = controller;
        this.json = json;
        this.bundleFile = Path.of(dataDir).resolve("kagent/bootstrap/bundle.pb");
    }

    void onStart(@Observes StartupEvent event) throws IOException {
        if (runtime.inActor()) {
            BootstrapBundle bundle = loadBundle(runtime.descriptor());
            JsonNode config = json.readTree(bundle.getConfigJson().toByteArray());
            LOG.debugf("bundle config: %s", config);
            String text = config.path("agent").path("instruction").asText("");
            this.instruction = text.isBlank() ? null : text;
            LOG.infof("loaded the kagent bundle for revision %s", bundle.getRevision());
        } else {
            LOG.info("not running in a kagent actor: using the built-in system prompt");
        }
        this.loaded = true;
    }

    /** True once start-up is finished. The readiness check waits for it. */
    public boolean loaded() {
        return loaded;
    }

    /** The system prompt from the AgentTemplate, if the template has one. */
    public Optional<String> instruction() {
        return Optional.ofNullable(instruction);
    }

    private BootstrapBundle loadBundle(KagentRuntime.Descriptor descriptor) throws IOException {
        if (Files.exists(bundleFile)) {
            try (InputStream in = Files.newInputStream(bundleFile)) {
                BootstrapBundle saved = BootstrapBundle.parseFrom(in);
                verify(descriptor, saved);
                return saved;
            }
        }
        BootstrapBundle fetched = controller.call(Duration.ofSeconds(20), () ->
                controller.bootstrap().withDeadlineAfter(3, java.util.concurrent.TimeUnit.SECONDS)
                        .getBootstrapConfig(BootstrapServiceGetBootstrapConfigRequest.getDefaultInstance())
                        .getBundle());
        verify(descriptor, fetched);
        save(fetched);
        return fetched;
    }

    private void verify(KagentRuntime.Descriptor descriptor, BootstrapBundle bundle) {
        if (bundle.getFormatVersion() != FORMAT_VERSION || !bundle.getRevision().equals(descriptor.revision())
                || !bundle.getSha256().equals(descriptor.sha256()) || !bundle.getSha256().equals(digest(bundle))) {
            throw new IllegalStateException("the bootstrap bundle does not match the descriptor kagent gave this actor");
        }
    }

    /**
     * SHA-256 over: the format version as a 32-bit big-endian integer, then for the revision, the
     * config JSON and the agent card JSON in this order, the length as a 64-bit big-endian integer
     * followed by the bytes. Same algorithm as kagent's go/api/bootstrap/bundle.go.
     */
    static String digest(BootstrapBundle bundle) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(ByteBuffer.allocate(4).putInt(bundle.getFormatVersion()).array());
            for (byte[] field : new byte[][] {
                    bundle.getRevision().getBytes(StandardCharsets.UTF_8),
                    bundle.getConfigJson().toByteArray(),
                    bundle.getAgentCardJson().toByteArray()}) {
                sha.update(ByteBuffer.allocate(8).putLong(field.length).array());
                sha.update(field);
            }
            return HexFormat.of().formatHex(sha.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void save(BootstrapBundle bundle) throws IOException {
        Files.createDirectories(bundleFile.getParent());
        Path tmp = Files.createTempFile(bundleFile.getParent(), "bundle-", ".tmp",
                java.nio.file.attribute.PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.write(tmp, bundle.toByteArray());
        Files.move(tmp, bundleFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}

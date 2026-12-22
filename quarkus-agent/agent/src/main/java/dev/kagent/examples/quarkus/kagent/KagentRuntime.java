package dev.kagent.examples.quarkus.kagent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * Answers one question: is this process running inside a kagent actor?
 *
 * <p>kagent tells an actor about itself in two ways:
 * <ul>
 *   <li>{@code KAGENT_BOOTSTRAP_JSON}: a small descriptor with the controller address and the
 *       digest of the configuration bundle. It is only set inside kagent.</li>
 *   <li>{@code /run/kagent/identity/name}: the actor name, {@code session-<uuid>}. The uuid is the
 *       session id that every TaskStore call is scoped to.</li>
 * </ul>
 * On a laptop neither exists, and the agent runs on its own, with tasks kept in memory.
 */
@ApplicationScoped
public class KagentRuntime {

    /** The controller's description of the configuration bundle this actor must load. */
    public record Descriptor(int formatVersion, String controlPlaneUrl, String revision, String sha256) {
    }

    static final String DESCRIPTOR_ENV = "KAGENT_BOOTSTRAP_JSON";
    static final Path IDENTITY_FILE = Path.of("/run/kagent/identity/name");

    private final Optional<Descriptor> descriptor;

    KagentRuntime(ObjectMapper json) throws IOException {
        String raw = System.getenv(DESCRIPTOR_ENV);
        if (raw == null || raw.isBlank()) {
            this.descriptor = Optional.empty();
            return;
        }
        JsonNode node = json.readTree(raw);
        this.descriptor = Optional.of(new Descriptor(
                node.path("format_version").asInt(),
                node.path("control_plane_url").asText(),
                node.path("revision").asText(),
                node.path("sha256").asText()));
    }

    public boolean inActor() {
        return descriptor.isPresent();
    }

    public Descriptor descriptor() {
        return descriptor.orElseThrow(() -> new IllegalStateException(DESCRIPTOR_ENV + " is not set"));
    }

    /** The session this actor serves, read from the identity file kagent mounts. */
    public String sessionId() {
        try {
            String name = Files.readString(IDENTITY_FILE, StandardCharsets.UTF_8).trim();
            if (!name.startsWith("session-")) {
                throw new IllegalStateException("unexpected actor name: " + name);
            }
            return UUID.fromString(name.substring("session-".length())).toString();
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + IDENTITY_FILE, e);
        }
    }
}

package dev.kagent.examples.quarkus.kagent;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.protobuf.ByteString;
import dev.kagent.examples.quarkus.kagent.proto.BootstrapBundle;
import org.junit.jupiter.api.Test;

class AgentConfigTest {

    /**
     * The expected value was computed with a separate implementation (Python's hashlib) of the
     * algorithm in kagent's go/api/bootstrap/bundle.go: SHA-256 over a 32-bit big-endian version,
     * then a 64-bit big-endian length and the bytes of the revision, the config, and the agent card.
     */
    @Test
    void digestFollowsTheKagentAlgorithm() {
        BootstrapBundle bundle = BootstrapBundle.newBuilder()
                .setFormatVersion(1)
                .setRevision("a".repeat(64))
                .setConfigJson(ByteString.copyFromUtf8("{\"agent\":{\"instruction\":\"hi\"}}"))
                .setAgentCardJson(ByteString.copyFromUtf8("{\"name\":\"n\"}"))
                .build();
        assertEquals("15311ab9d0c3047ac98c8a7a585dc1d0988747119212cfdcec029ef38ccbe8e8", AgentConfig.digest(bundle));
    }
}

package dev.kagent.examples.quarkus.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentToolsTest {

    @TempDir
    Path dir;

    @Test
    void writesAndReadsAFile() throws IOException {
        AgentTools tools = new AgentTools(dir.toString());
        tools.writeFile("hello.txt", "substrate");
        assertEquals("substrate", tools.readFile("hello.txt"));
        assertTrue(tools.listFiles().contains("hello.txt"));
    }

    @Test
    void refusesToLeaveTheWorkspace() throws IOException {
        AgentTools tools = new AgentTools(dir.toString());
        assertThrows(IllegalArgumentException.class, () -> tools.writeFile("../escape.txt", "x"));
        assertThrows(IllegalArgumentException.class, () -> tools.readFile("/etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> tools.writeFile("sub/dir.txt", "x"));
    }
}

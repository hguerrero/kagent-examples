package com.example.sandboxagent.agent;

import com.example.sandboxagent.sandbox.ExecResult;
import com.example.sandboxagent.sandbox.SandboxManager;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * The tools the model can call. Each one works in the calling session's sandbox, which
 * {@link SandboxManager} creates and manages through kagent's MCP server. The model sees "run this"
 * and gets output back. It never sees a sandbox id.
 *
 * <p>{@code @ToolMemoryId} is the chat session id, the same one the AI service uses for memory.
 * LangChain4j fills it in, and the model cannot see or change it, so one session can never reach
 * another session's sandbox.
 */
@ApplicationScoped
public class SandboxTools {

    private static final Logger LOG = Logger.getLogger(SandboxTools.class);

    /** What one tool result may add to the model's context. */
    private static final int MAX_CHARS = 8_000;

    @Inject
    SandboxManager sandboxes;

    @Tool("Run Python code in your sandbox and return its output. Each call is a new process, so "
            + "variables do not carry over, but files in /data/workspace do. Use print() to see values. "
            + "pandas and numpy are installed. There is no internet access.")
    public String runPython(@ToolMemoryId String sessionId, @P("Python source code to run") String code) {
        return run(sessionId, "python", code);
    }

    @Tool("Run a shell command (sh -c) in the sandbox's /data/workspace directory and return its output. "
            + "Each command is a fresh process, so cd and shell variables do not carry over, but files do. "
            + "There is no internet access.")
    public String runShell(@ToolMemoryId String sessionId, @P("The shell command") String command) {
        return run(sessionId, "shell", command);
    }

    @Tool("Write a text file in the sandbox. A relative path is inside /data/workspace. Overwrites the "
            + "file if it exists. Files persist between calls. The limit is 1 MiB.")
    public String writeFile(
            @ToolMemoryId String sessionId,
            @P("File path, for example data.csv or src/main.py") String path,
            @P("The complete file content") String content) {
        return guarded(sessionId, "write " + path, () -> sandboxes.writeFile(sessionId, path, content));
    }

    @Tool("Read a text file from the sandbox. A relative path is inside /data/workspace. Returns numbered "
            + "lines. A long file is cut, and the result says which offset to continue from.")
    public String readFile(
            @ToolMemoryId String sessionId,
            @P("File path") String path,
            @P("The first line to read, from 1. Use 0 to start at the top") int offset) {
        return guarded(sessionId, "read " + path, () -> sandboxes.readFile(sessionId, path, offset, 0));
    }

    private String run(String sessionId, String language, String code) {
        LOG.infof("[%s] tool %s:%n%s", sessionId, language, code);
        return guarded(sessionId, language, () -> sandboxes.exec(sessionId, language, code).forModel(MAX_CHARS));
    }

    private String guarded(String sessionId, String what, java.util.function.Supplier<String> action) {
        try {
            return action.get();
        } catch (RuntimeException e) {
            // Give the model the failure as text. It can explain it or try something else.
            LOG.warnf("[%s] %s failed: %s", sessionId, what, e.getMessage());
            return "The sandbox failed to do this: " + e.getMessage();
        }
    }
}

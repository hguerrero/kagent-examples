package com.example.sandboxagent.agent;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import io.quarkiverse.langchain4j.RegisterAiService;

/**
 * The agent. Quarkus LangChain4j implements this interface: it keeps a chat memory per
 * {@code sessionId} and runs the tool-calling loop, calling {@link SandboxTools} until the model
 * gives a final answer.
 *
 * <p>{@code NoToolProviderSupplier} matters. With the MCP extension on the classpath, Quarkus would
 * otherwise hand the model every tool kagent's MCP server has: sessions, checkpoints, sandboxes,
 * with the sandbox ids. The model gets the four tools in {@code SandboxTools} and nothing else.
 */
@RegisterAiService(tools = SandboxTools.class, toolProviderSupplier = RegisterAiService.NoToolProviderSupplier.class)
public interface CodingAgent {

    @SystemMessage("""
            You are a careful coding and data-analysis assistant. You have a private Linux sandbox
            where you can run Python and shell commands.

            - Do not guess at results you can compute. Write code, run it with the tools, and answer
              from the actual output.
            - Each Python run is a new process. Variables from an earlier call are gone, but files
              in /data/workspace stay. Keep what you need later in a file: write data to CSV or JSON,
              and keep reusable code in a module you import.
            - The sandbox has no internet access. Work with the data the user gives you and with the
              installed libraries (pandas, numpy, the standard library).
            - If a run fails, read stderr, fix the code and try again. Do not repeat the same failing code.
            - If a tool result starts with a note, read it. It tells you something about the sandbox
              itself, for example that your files are gone.
            - Keep answers short. Show the key output and say what it means.
            """)
    String chat(@MemoryId String sessionId, @UserMessage String message);
}

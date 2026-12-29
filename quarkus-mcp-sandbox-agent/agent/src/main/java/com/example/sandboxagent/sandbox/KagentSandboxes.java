package com.example.sandboxagent.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.service.tool.ToolExecutionResult;
import io.quarkiverse.langchain4j.mcp.runtime.McpClientName;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A typed client for the sandbox tools of kagent's MCP server.
 *
 * <p>This is the whole integration with kagent. Every method is one MCP tool call
 * ({@code create_sandbox}, {@code start_sandbox_process} and so on) made through the LangChain4j MCP
 * client that Quarkus configures from {@code quarkus.langchain4j.mcp.kagent.*}. The model never sees
 * these tools. {@link SandboxManager} calls them, and the model gets four simpler tools.
 */
@ApplicationScoped
public class KagentSandboxes {

    @Inject
    @McpClientName("kagent")
    McpClient mcp;

    @Inject
    ObjectMapper json;

    /** A sandbox as kagent reports it. State and operation have their {@code RUNTIME_*_} prefix removed. */
    public record SandboxInfo(String id, String name, String state, String operation, String expiresAt) {

        /** Ready for guest calls: READY, with no lifecycle work pending. */
        public boolean usable() {
            return state.equals("READY") && operation.equals("NONE");
        }

        /** Gone for good: deleted, or on its way. A new sandbox has to replace it. */
        public boolean gone() {
            return state.equals("DELETED") || state.equals("DELETING") || state.equals("FAILED");
        }
    }

    /** A process in a sandbox. {@code exitCode} is set once the state is EXITED. */
    public record ProcessInfo(String state, Integer exitCode) {
        public boolean exited() {
            return state.equals("EXITED");
        }
    }

    /** One read of a process's output, and the offsets to continue from. */
    public record Output(String stdout, String stderr, long stdoutOffset, long stderrOffset, boolean truncated) {}

    /** The tools this class calls. */
    private static final List<String> REQUIRED_TOOLS = List.of(
            "create_sandbox", "get_sandbox", "list_sandboxes", "suspend_sandbox", "resume_sandbox",
            "delete_sandbox", "start_sandbox_process", "get_sandbox_process", "kill_sandbox_process",
            "read_sandbox_outputs", "write_sandbox_file", "read_sandbox_file");

    /**
     * Reads kagent's tool list and checks that the sandbox tools are there. It also gives the MCP
     * client the list it wants before the first call. Returns the names of the missing tools.
     */
    public List<String> missingTools() {
        List<String> advertised = mcp.listTools().stream().map(t -> t.name()).toList();
        return REQUIRED_TOOLS.stream().filter(t -> !advertised.contains(t)).toList();
    }

    // ------------------------------------------------------------------ lifecycle

    public SandboxInfo create(String namespace, String template, String requestId, String name, long ttlSeconds) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("namespace", namespace);
        args.put("template", template);
        args.put("request_id", requestId);
        args.put("name", name);
        args.put("ttl_seconds", ttlSeconds);
        return sandbox(call("create_sandbox", args));
    }

    public SandboxInfo get(String id) {
        return sandbox(call("get_sandbox", Map.of("sandbox_id", id)));
    }

    public SandboxInfo suspend(String id) {
        return sandbox(call("suspend_sandbox", Map.of("sandbox_id", id)));
    }

    public SandboxInfo resume(String id) {
        return sandbox(call("resume_sandbox", Map.of("sandbox_id", id)));
    }

    public SandboxInfo delete(String id) {
        return sandbox(call("delete_sandbox", Map.of("sandbox_id", id)));
    }

    /** Every sandbox the agent's identity owns, across pages. */
    public List<SandboxInfo> list() {
        List<SandboxInfo> all = new ArrayList<>();
        String token = null;
        do {
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("page_size", 100);
            if (token != null) {
                args.put("page_token", token);
            }
            JsonNode page = call("list_sandboxes", args);
            page.path("sandboxes").forEach(n -> all.add(sandbox(n)));
            token = page.path("next_page_token").asText("");
        } while (!token.isEmpty());
        return all;
    }

    // ------------------------------------------------------------------ guest: processes and files

    /** Starts {@code command} (an argv list) and returns its process id without waiting for it. */
    public String startProcess(String id, List<String> command) {
        return call("start_sandbox_process", Map.of("sandbox_id", id, "command", command))
                .path("process_id").asText();
    }

    public ProcessInfo process(String id, String processId) {
        JsonNode n = call("get_sandbox_process", Map.of("sandbox_id", id, "process_id", processId));
        return new ProcessInfo(
                stripPrefix(n.path("state").asText(), "PROCESS_STATE_"),
                n.hasNonNull("exit_code") ? n.get("exit_code").asInt() : null);
    }

    public void kill(String id, String processId) {
        call("kill_sandbox_process", Map.of("sandbox_id", id, "process_id", processId));
    }

    /** Reads the output available now, from the given offsets. It does not wait for more. */
    public Output outputs(String id, String processId, long stdoutOffset, long stderrOffset) {
        JsonNode n = call("read_sandbox_outputs", Map.of(
                "sandbox_id", id, "process_id", processId,
                "stdout_offset", stdoutOffset, "stderr_offset", stderrOffset));
        return new Output(
                decode(n.path("stdout_base64").asText()),
                decode(n.path("stderr_base64").asText()),
                n.path("stdout_offset").asLong(),
                n.path("stderr_offset").asLong(),
                n.path("truncated").asBoolean());
    }

    /** Replaces a file. A relative path is inside /data/workspace. kagent accepts up to 1 MiB per call. */
    public long writeFile(String id, String path, byte[] data) {
        String encoded = Base64.getEncoder().encodeToString(data);
        return call("write_sandbox_file", Map.of("sandbox_id", id, "path", path, "data_base64", encoded))
                .path("bytes_written").asLong();
    }

    /** Reads a text file as kagent returns it: numbered lines, with a hint when there are more. */
    public String readFile(String id, String path, int offset, int limit) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("sandbox_id", id);
        args.put("path", path);
        if (offset > 0) {
            args.put("offset", offset);
        }
        if (limit > 0) {
            args.put("limit", limit);
        }
        return text(callRaw("read_sandbox_file", args));
    }

    // ------------------------------------------------------------------ plumbing

    /** Calls a tool whose result is structured JSON, which kagent also sends as text. */
    private JsonNode call(String tool, Map<String, Object> args) {
        String text = text(callRaw(tool, args));
        try {
            return json.readTree(text);
        } catch (Exception e) {
            throw new KagentException("kagent's " + tool + " returned something that is not JSON: " + text, e);
        }
    }

    /**
     * One MCP {@code tools/call}. kagent reports a failed call as a normal response with
     * {@code isError} set, so a failure is read from the result and not from an exception.
     */
    private ToolExecutionResult callRaw(String tool, Map<String, Object> args) {
        ToolExecutionResult result;
        try {
            result = mcp.executeTool(ToolExecutionRequest.builder()
                    .name(tool)
                    .arguments(json.writeValueAsString(args))
                    .build());
        } catch (Exception e) {
            throw new KagentException("Could not reach kagent's MCP server for " + tool + ": " + e.getMessage(), e);
        }
        if (result.isError()) {
            throw new KagentException(tool + " failed: " + result.resultText());
        }
        return result;
    }

    private static String text(ToolExecutionResult result) {
        return result.resultText() == null ? "" : result.resultText();
    }

    private SandboxInfo sandbox(JsonNode n) {
        return new SandboxInfo(
                n.path("id").asText(),
                n.path("name").asText(""),
                stripPrefix(n.path("state").asText(), "RUNTIME_STATE_"),
                stripPrefix(n.path("operation").asText(), "RUNTIME_OPERATION_"),
                n.path("expires_at").asText(""));
    }

    private static String stripPrefix(String value, String prefix) {
        return value.startsWith(prefix) ? value.substring(prefix.length()) : value;
    }

    private static String decode(String base64) {
        return base64.isEmpty() ? "" : new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
    }
}

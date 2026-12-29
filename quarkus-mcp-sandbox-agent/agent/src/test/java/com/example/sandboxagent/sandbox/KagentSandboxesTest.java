package com.example.sandboxagent.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.sandboxagent.sandbox.KagentSandboxes.Output;
import com.example.sandboxagent.sandbox.KagentSandboxes.SandboxInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.service.tool.ToolExecutionResult;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** Checks how {@link KagentSandboxes} turns kagent's MCP results into Java values. */
class KagentSandboxesTest {

    static final ObjectMapper JSON = new ObjectMapper();

    /** A KagentSandboxes whose MCP client answers every call with {@code answer}, and records the calls. */
    static KagentSandboxes with(List<ToolExecutionRequest> calls, Function<ToolExecutionRequest, ToolExecutionResult> answer) {
        KagentSandboxes k = new KagentSandboxes();
        k.json = JSON;
        k.mcp = (McpClient) Proxy.newProxyInstance(KagentSandboxesTest.class.getClassLoader(),
                new Class<?>[] {McpClient.class}, (proxy, method, args) -> {
                    if (method.getName().equals("executeTool")) {
                        ToolExecutionRequest request = (ToolExecutionRequest) args[0];
                        calls.add(request);
                        return answer.apply(request);
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        return k;
    }

    static ToolExecutionResult ok(String json) {
        return ToolExecutionResult.builder().isError(false).resultText(json).build();
    }

    static ToolExecutionResult error(String text) {
        return ToolExecutionResult.builder().isError(true).resultText(text).build();
    }

    @Test
    void createSendsTheArgumentsKagentExpectsAndStripsTheEnumPrefixes() throws Exception {
        List<ToolExecutionRequest> calls = new ArrayList<>();
        KagentSandboxes k = with(calls, r -> ok("""
                {"id":"abc","name":"qsa-demo","state":"RUNTIME_STATE_READY","operation":"RUNTIME_OPERATION_NONE",
                 "expires_at":"2026-01-01T00:00:00Z","sandbox_template":{"namespace":"kagent","name":"python-data"}}"""));

        SandboxInfo info = k.create("kagent", "python-data", "req-1", "qsa-demo", 7200);

        assertEquals("READY", info.state());
        assertEquals("NONE", info.operation());
        assertTrue(info.usable());
        assertEquals("create_sandbox", calls.get(0).name());
        JsonNode args = JSON.readTree(calls.get(0).arguments());
        assertEquals("kagent", args.get("namespace").asText());
        assertEquals("python-data", args.get("template").asText());
        assertEquals("req-1", args.get("request_id").asText());
        assertEquals(7200, args.get("ttl_seconds").asLong());
    }

    @Test
    void aSandboxWithPendingWorkIsNotUsable() {
        assertFalse(new SandboxInfo("a", "n", "READY", "RESUME", "").usable());
        assertFalse(new SandboxInfo("a", "n", "SUSPENDED", "NONE", "").usable());
        assertTrue(new SandboxInfo("a", "n", "DELETED", "NONE", "").gone());
    }

    @Test
    void aToolErrorBecomesAKagentExceptionWithKagentsMessage() {
        KagentSandboxes k = with(new ArrayList<>(), r -> error("Sandbox or process not found"));
        KagentException e = assertThrows(KagentException.class, () -> k.get("abc"));
        assertTrue(e.getMessage().contains("Sandbox or process not found"));
        assertTrue(SandboxManager.isNotFound(e));
    }

    @Test
    void outputsAreDecodedAndCarryTheirOffsets() {
        String out = Base64.getEncoder().encodeToString("héllo\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        KagentSandboxes k = with(new ArrayList<>(), r -> ok(
                "{\"stdout_base64\":\"" + out + "\",\"stderr_base64\":\"\",\"stdout_offset\":7,\"stderr_offset\":0,\"truncated\":false}"));

        Output o = k.outputs("abc", "proc-1", 0, 0);

        assertEquals("héllo\n", o.stdout());
        assertEquals(7, o.stdoutOffset());
        assertFalse(o.truncated());
    }

    @Test
    void exitCodeIsOnlyThereOnceTheProcessExited() {
        KagentSandboxes running = with(new ArrayList<>(), r -> ok("{\"process_id\":\"p\",\"state\":\"PROCESS_STATE_RUNNING\"}"));
        assertFalse(running.process("abc", "p").exited());
        assertEquals(null, running.process("abc", "p").exitCode());

        KagentSandboxes done = with(new ArrayList<>(),
                r -> ok("{\"process_id\":\"p\",\"state\":\"PROCESS_STATE_EXITED\",\"exit_code\":3}"));
        assertTrue(done.process("abc", "p").exited());
        assertEquals(3, done.process("abc", "p").exitCode());
    }

    @Test
    void listFollowsPageTokens() {
        List<ToolExecutionRequest> calls = new ArrayList<>();
        KagentSandboxes k = with(calls, r -> calls.size() == 1
                ? ok("{\"sandboxes\":[{\"id\":\"1\",\"name\":\"a\",\"state\":\"RUNTIME_STATE_READY\",\"operation\":\"RUNTIME_OPERATION_NONE\"}],\"next_page_token\":\"t2\"}")
                : ok("{\"sandboxes\":[{\"id\":\"2\",\"name\":\"b\",\"state\":\"RUNTIME_STATE_SUSPENDED\",\"operation\":\"RUNTIME_OPERATION_NONE\"}]}"));

        List<SandboxInfo> all = k.list();

        assertEquals(List.of("1", "2"), all.stream().map(SandboxInfo::id).toList());
        assertEquals(2, calls.size());
        assertTrue(calls.get(1).arguments().contains("t2"));
    }

    @Test
    void writeFileSendsBase64() throws Exception {
        List<ToolExecutionRequest> calls = new ArrayList<>();
        KagentSandboxes k = with(calls, r -> ok("{\"bytes_written\":5}"));

        long written = k.writeFile("abc", "a.txt", "hello".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertEquals(5, written);
        assertEquals("aGVsbG8=", JSON.readTree(calls.get(0).arguments()).get("data_base64").asText());
    }
}

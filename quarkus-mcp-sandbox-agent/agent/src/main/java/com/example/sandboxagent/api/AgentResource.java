package com.example.sandboxagent.api;

import com.example.sandboxagent.agent.CodingAgent;
import com.example.sandboxagent.sandbox.ExecResult;
import com.example.sandboxagent.sandbox.KagentException;
import com.example.sandboxagent.sandbox.SandboxManager;
import com.example.sandboxagent.sandbox.SandboxManager.SandboxView;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.jboss.resteasy.reactive.server.ServerExceptionMapper;

/**
 * HTTP API for the agent and its sandboxes.
 *
 * <p>{@code /chat} is the agent. The {@code /sandboxes} endpoints drive the lifecycle on its own,
 * so you can watch a sandbox suspend and resume without involving the model.
 */
@Path("/")
@Produces(MediaType.APPLICATION_JSON)
public class AgentResource {

    private static final Pattern SESSION_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    @Inject
    CodingAgent agent;

    @Inject
    SandboxManager sandboxes;

    public record ChatResponse(String sessionId, String reply, SandboxView sandbox) {}

    public record ExecRequest(String language, String code) {}

    /** Send a message to the agent. The session id selects both its chat memory and its sandbox. */
    @POST
    @Path("/chat/{sessionId}")
    @Consumes(MediaType.TEXT_PLAIN)
    public ChatResponse chat(@PathParam("sessionId") String sessionId, String message) {
        checkSession(sessionId);
        String reply = agent.chat(sessionId, message);
        return new ChatResponse(sessionId, reply, sandboxes.describe(sessionId));
    }

    @GET
    @Path("/sandboxes")
    public List<SandboxView> list() {
        return sandboxes.list();
    }

    @GET
    @Path("/sandboxes/{sessionId}")
    public Response describe(@PathParam("sessionId") String sessionId) {
        checkSession(sessionId);
        SandboxView view = sandboxes.describe(sessionId);
        return view == null
                ? Response.status(Response.Status.NOT_FOUND).entity(Map.of("error", "no sandbox")).build()
                : Response.ok(view).build();
    }

    /** Runs code directly, with no model in the loop. */
    @POST
    @Path("/sandboxes/{sessionId}/exec")
    @Consumes(MediaType.APPLICATION_JSON)
    public ExecResult exec(@PathParam("sessionId") String sessionId, ExecRequest request) {
        checkSession(sessionId);
        if (request == null || request.code() == null) {
            throw new IllegalArgumentException("code is required");
        }
        String language = request.language() == null ? "python" : request.language();
        if (!language.equals("python") && !language.equals("shell")) {
            throw new IllegalArgumentException("language must be python or shell");
        }
        return sandboxes.exec(sessionId, language, request.code());
    }

    @POST
    @Path("/sandboxes/{sessionId}/suspend")
    public SandboxView suspend(@PathParam("sessionId") String sessionId) {
        checkSession(sessionId);
        return sandboxes.suspend(sessionId);
    }

    @POST
    @Path("/sandboxes/{sessionId}/resume")
    public SandboxView resume(@PathParam("sessionId") String sessionId) {
        checkSession(sessionId);
        return sandboxes.resume(sessionId);
    }

    @DELETE
    @Path("/sandboxes/{sessionId}")
    public Response destroy(@PathParam("sessionId") String sessionId) {
        checkSession(sessionId);
        sandboxes.destroy(sessionId);
        return Response.noContent().build();
    }

    private static void checkSession(String sessionId) {
        if (!SESSION_ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("session id must match " + SESSION_ID.pattern());
        }
    }

    @ServerExceptionMapper
    public Response kagentError(KagentException e) {
        return Response.status(Response.Status.BAD_GATEWAY).entity(Map.of("error", e.getMessage())).build();
    }

    @ServerExceptionMapper
    public Response badRequest(IllegalArgumentException e) {
        return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", e.getMessage())).build();
    }
}

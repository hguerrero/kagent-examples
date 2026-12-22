package dev.kagent.examples.quarkus.agent;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import dev.kagent.examples.quarkus.kagent.AgentConfig;
import dev.kagent.examples.quarkus.kagent.DispatchFence;
import dev.kagent.examples.quarkus.kagent.KagentTaskStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.TextPart;
import org.jboss.logging.Logger;

/**
 * Connects A2A to the LangChain4j agent. One call to {@link #execute} is one turn.
 *
 * <p>The steps matter, and the order does too:
 * <ol>
 *   <li>Take the dispatch id from the request headers.</li>
 *   <li>Emit {@code submitted} and {@code working}, and wait until the controller has stored the
 *       task. Only then call the model.</li>
 *   <li>Run the agent and emit its answer as an artifact.</li>
 *   <li>Emit {@code completed} last. The task store settles the task on that save, and the
 *       controller may suspend the actor right after. Nothing may happen after it.</li>
 * </ol>
 */
@ApplicationScoped
public class AssistantExecutor {

    private static final Logger LOG = Logger.getLogger(AssistantExecutor.class);

    static final String DEFAULT_INSTRUCTIONS = """
            You are a note-taking agent. You keep notes as text files in your workspace, using your tools.
            Check the workspace before you answer questions about files. Keep your answers short.""";

    private final Assistant assistant;
    private final AgentConfig config;
    private final DispatchFence dispatch;
    private final KagentTaskStore tasks;

    AssistantExecutor(Assistant assistant, AgentConfig config, DispatchFence dispatch, KagentTaskStore tasks) {
        this.assistant = assistant;
        this.config = config;
        this.dispatch = dispatch;
        this.tasks = tasks;
    }

    @Produces
    AgentExecutor agentExecutor() {
        return new AgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) throws A2AError {
                runTurn(context, emitter);
            }

            @Override
            public void cancel(RequestContext context, AgentEmitter emitter) throws A2AError {
                emitter.cancel();
            }
        };
    }

    private void runTurn(RequestContext context, AgentEmitter emitter) {
        dispatch.set(dispatchId(context));
        LOG.debugf("turn for task %s, dispatch id %s", context.getTaskId(), dispatch.current());

        if (context.getTask() == null) {
            emitter.submit();
        }
        emitter.startWork();
        try {
            tasks.awaitActive(context.getTaskId(), Duration.ofSeconds(30));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            emitter.fail(emitter.newAgentMessage(List.of(new TextPart("interrupted")), null));
            return;
        } catch (Exception e) {
            LOG.error("the controller did not accept the task", e);
            emitter.fail(emitter.newAgentMessage(List.of(new TextPart("the controller did not accept the task: " + e.getMessage())), null));
            return;
        }

        try {
            String instructions = config.instruction().orElse(DEFAULT_INSTRUCTIONS);
            String answer = assistant.chat(context.getContextId(), instructions, context.getUserInput("\n"));
            emitter.addArtifact(List.of(new TextPart(answer)));
            emitter.complete();
        } catch (RuntimeException e) {
            LOG.error("the agent failed", e);
            emitter.fail(emitter.newAgentMessage(List.of(new TextPart("the agent failed: " + e.getMessage())), null));
        }
    }

    @SuppressWarnings("unchecked")
    private static String dispatchId(RequestContext context) {
        if (context.getCallContext() == null) {
            return null;
        }
        Object headers = context.getCallContext().getState().get("headers");
        return headers instanceof Map<?, ?> map ? ((Map<String, String>) map).get(DispatchFence.HEADER) : null;
    }
}

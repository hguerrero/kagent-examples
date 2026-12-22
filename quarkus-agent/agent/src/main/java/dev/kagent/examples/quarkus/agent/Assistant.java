package dev.kagent.examples.quarkus.agent;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import io.quarkiverse.langchain4j.RegisterAiService;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * The agent itself: one LangChain4j AI service.
 *
 * <p>Nothing in this interface knows about kagent, A2A, or Substrate. It takes a conversation id,
 * a system prompt, and a user message, and it returns text. That is why it runs the same way on
 * your laptop and inside a sandbox.
 *
 * <p>{@code @ApplicationScoped} matters. A Quarkus AI service is request scoped by default, and its
 * chat memory is dropped when the request ends. The A2A SDK calls the agent from its own threads,
 * and a conversation spans many calls, so the service must live as long as the application.
 */
@ApplicationScoped
@RegisterAiService(tools = AgentTools.class)
public interface Assistant {

    /**
     * @param conversation memory key. The A2A context id, which kagent sets to the session id.
     * @param instructions the system prompt. Comes from the AgentTemplate when kagent delivers one.
     */
    @SystemMessage("{instructions}")
    String chat(@MemoryId String conversation, @V("instructions") String instructions,
            @UserMessage String message);
}

package dev.kagent.examples.quarkus.agent;

import java.util.List;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import org.a2aproject.sdk.server.PublicAgentCard;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentSkill;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The agent card: who this agent is and where to reach it.
 *
 * <p>This card is what you see when you run the agent on your laptop. In kagent, the controller
 * builds the card from the AgentTemplate and serves it to callers itself, and the card it serves
 * always points at gRPC on port 80 of the actor. This one is still needed: the SDK refuses to start
 * without a card, and it checks that the transports in it exist on the classpath.
 */
@ApplicationScoped
public class AgentCardProducer {

    @ConfigProperty(name = "quarkus.http.port")
    int httpPort;

    @Produces
    @PublicAgentCard
    public AgentCard agentCard() {
        String url = "localhost:" + httpPort;
        return AgentCard.builder()
                .name("quarkus-agent")
                .description("A Quarkus and LangChain4j agent that keeps notes in a workspace.")
                .version("1.0.0")
                .supportedInterfaces(List.of(
                        new AgentInterface(TransportProtocol.JSONRPC.asString(), "http://" + url),
                        new AgentInterface(TransportProtocol.GRPC.asString(), url)))
                .capabilities(AgentCapabilities.builder().streaming(true).pushNotifications(false).build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of(AgentSkill.builder()
                        .id("workspace-notes")
                        .name("Workspace notes")
                        .description("Writes, reads, and lists text files in its workspace, and remembers the conversation.")
                        .tags(List.of("notes", "files"))
                        .build()))
                .build();
    }
}

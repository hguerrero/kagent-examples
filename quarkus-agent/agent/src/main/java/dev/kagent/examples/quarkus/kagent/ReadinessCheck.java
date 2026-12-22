package dev.kagent.examples.quarkus.kagent;

import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;

import jakarta.enterprise.context.ApplicationScoped;

/**
 * Substrate probes {@code GET /readyz} on port 8081 and snapshots the actor as soon as it answers
 * 200. Answering 200 before start-up is finished would freeze an agent that cannot serve yet.
 */
@Readiness
@ApplicationScoped
public class ReadinessCheck implements HealthCheck {

    private final AgentConfig config;

    ReadinessCheck(AgentConfig config) {
        this.config = config;
    }

    @Override
    public HealthCheckResponse call() {
        return config.loaded() ? HealthCheckResponse.up("quarkus-agent") : HealthCheckResponse.down("quarkus-agent");
    }
}

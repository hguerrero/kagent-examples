package dev.kagent.examples.quarkus.kagent;

import jakarta.enterprise.context.ApplicationScoped;

/**
 * Remembers the dispatch id of the message being processed.
 *
 * <p>Before the kagent gateway forwards a message to an actor, it reserves a <em>dispatch</em> in
 * the controller. This stops the controller from suspending the actor while a message is on its
 * way. The gateway sends the reservation's id in the {@code x-kagent-dispatch-id} gRPC header, and
 * the actor must repeat it on its first task save, which turns the reservation into active work.
 *
 * <p>The A2A SDK's {@code TaskStore.save(task)} does not see the request headers, so the executor
 * parks the id here. That is safe because kagent never runs two messages at once in one actor.
 */
@ApplicationScoped
public class DispatchFence {

    public static final String HEADER = "x-kagent-dispatch-id";

    private volatile String current;

    public void set(String dispatchId) {
        this.current = dispatchId;
    }

    public String current() {
        return current;
    }
}

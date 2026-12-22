package dev.kagent.examples.quarkus.kagent;

import java.net.URI;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import dev.kagent.examples.quarkus.kagent.proto.BootstrapServiceGrpc;
import dev.kagent.examples.quarkus.kagent.proto.TaskStoreServiceGrpc;
import io.grpc.ClientInterceptor;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * A gRPC client for the two private services the kagent controller offers to an actor:
 * {@code BootstrapService} (the configuration bundle) and {@code TaskStoreService} (task state).
 *
 * <p>Every call carries {@code authorization: Bearer placeholder}. The placeholder is not a secret.
 * Substrate's egress gateway replaces it with the actor's own short-lived token. Without a header
 * to replace, the gateway forwards the call as is and the controller rejects it.
 */
@ApplicationScoped
public class ControllerClient {

    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private final KagentRuntime runtime;
    private volatile ManagedChannel channel;

    ControllerClient(KagentRuntime runtime) {
        this.runtime = runtime;
    }

    public BootstrapServiceGrpc.BootstrapServiceBlockingStub bootstrap() {
        return BootstrapServiceGrpc.newBlockingStub(channel()).withInterceptors(placeholderAuth());
    }

    public TaskStoreServiceGrpc.TaskStoreServiceBlockingStub taskStore() {
        return TaskStoreServiceGrpc.newBlockingStub(channel()).withInterceptors(placeholderAuth());
    }

    /**
     * Runs a call and retries it while the controller is briefly unreachable. A controller restart
     * shows up in the actor as UNAVAILABLE, and a retry of the same request is safe because the
     * TaskStore answers a repeated save with the version it already committed.
     */
    public <T> T call(java.time.Duration budget, Supplier<T> call) {
        long deadline = System.nanoTime() + budget.toNanos();
        long delayMs = 100;
        while (true) {
            try {
                return call.get();
            } catch (StatusRuntimeException e) {
                Status.Code code = e.getStatus().getCode();
                boolean transientFailure = code == Status.Code.UNAVAILABLE || code == Status.Code.DEADLINE_EXCEEDED;
                if (!transientFailure || System.nanoTime() > deadline) {
                    throw e;
                }
                sleep(delayMs / 2 + ThreadLocalRandom.current().nextLong(delayMs / 2 + 1));
                delayMs = Math.min(delayMs * 2, 1000);
            }
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while retrying", e);
        }
    }

    private static ClientInterceptor placeholderAuth() {
        Metadata headers = new Metadata();
        headers.put(AUTHORIZATION, "Bearer placeholder");
        return MetadataUtils.newAttachHeadersInterceptor(headers);
    }

    private ManagedChannel channel() {
        ManagedChannel c = channel;
        if (c == null) {
            synchronized (this) {
                if (channel == null) {
                    // control_plane_url is scheme://host:port with nothing else, for example
                    // http://kagent-controller.kagent.svc:8083
                    URI url = URI.create(runtime.descriptor().controlPlaneUrl());
                    int port = url.getPort() != -1 ? url.getPort() : ("https".equals(url.getScheme()) ? 443 : 80);
                    ManagedChannelBuilder<?> builder = ManagedChannelBuilder.forAddress(url.getHost(), port)
                            .maxInboundMessageSize(4 * 1024 * 1024);
                    if (!"https".equals(url.getScheme())) {
                        builder.usePlaintext();
                    }
                    channel = builder.build();
                }
                c = channel;
            }
        }
        return c;
    }

    @PreDestroy
    void close() throws InterruptedException {
        ManagedChannel c = channel;
        if (c != null) {
            c.shutdown().awaitTermination(2, TimeUnit.SECONDS);
        }
    }
}

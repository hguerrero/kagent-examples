package dev.kagent.examples.quarkus.kagent;

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.quarkus.grpc.GlobalInterceptor;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * Removes the {@code tenant} field from every incoming A2A request.
 *
 * <p>The kagent gateway addresses an agent as {@code namespace/name} and sends that string as the
 * A2A <em>tenant</em> on each request it forwards. kagent's own Go runtime ignores it. The Java A2A
 * SDK takes a tenant to be a multi-tenancy key, and rejects anything with a slash in it with
 * {@code Tenant contains invalid characters}. An actor serves one agent, so there is nothing to
 * separate, and clearing the field is correct.
 */
@GlobalInterceptor
@ApplicationScoped
public class TenantInterceptor implements ServerInterceptor {

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
            ServerCallHandler<ReqT, RespT> next) {
        return new SimpleForwardingServerCallListener<>(next.startCall(call, headers)) {
            @Override
            @SuppressWarnings("unchecked")
            public void onMessage(ReqT message) {
                super.onMessage((ReqT) withoutTenant(message));
            }
        };
    }

    static Object withoutTenant(Object request) {
        if (request instanceof Message message) {
            FieldDescriptor tenant = message.getDescriptorForType().findFieldByName("tenant");
            if (tenant != null && message.hasField(tenant)) {
                return message.toBuilder().clearField(tenant).build();
            }
        }
        return request;
    }
}

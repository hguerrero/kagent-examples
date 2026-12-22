package dev.kagent.examples.quarkus.kagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.a2aproject.sdk.grpc.GetTaskRequest;
import org.a2aproject.sdk.grpc.SendMessageRequest;
import org.junit.jupiter.api.Test;

class TenantInterceptorTest {

    @Test
    void clearsTheNamespaceSlashNameTenantThatKagentSends() {
        SendMessageRequest request = SendMessageRequest.newBuilder().setTenant("kagent/quarkus").build();
        SendMessageRequest cleaned = (SendMessageRequest) TenantInterceptor.withoutTenant(request);
        assertEquals("", cleaned.getTenant());
    }

    @Test
    void worksOnEveryRequestType() {
        GetTaskRequest request = GetTaskRequest.newBuilder().setId("t1").setTenant("kagent/quarkus").build();
        GetTaskRequest cleaned = (GetTaskRequest) TenantInterceptor.withoutTenant(request);
        assertEquals("", cleaned.getTenant());
        assertEquals("t1", cleaned.getId());
    }

    @Test
    void leavesARequestWithoutTenantAlone() {
        SendMessageRequest request = SendMessageRequest.getDefaultInstance();
        assertSame(request, TenantInterceptor.withoutTenant(request));
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.SessionContextHolder;
import com.openjiuwen.service.adapters.agentcore.ext.guardrail.GuardrailAuditScope.Bound;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;
import com.openjiuwen.service.spec.dto.ServeRequest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 身份解析：会话来自引擎会话上下文，租户、任务来自请求对象，调用链来自轨迹链路载体。
 *
 * @since 0.1.1
 */
class GuardrailAuditIdentityTest {
    @AfterEach
    void clearSession() {
        SessionContextHolder.clearCurrentSession();
    }

    @Test
    void requestBoundFieldsDoNotNeedTheTrajectoryChain() {
        // 这三个字段不依赖轨迹链路开关：它们本来就在请求对象上，服务入口按会话登记。
        SessionGuardrailAuditIdentity identity = new SessionGuardrailAuditIdentity(null);

        try (var scope = GuardrailAuditScope.open(request("conv-1", "tenant-a", "task-9"))) {
            inSession("conv-1");
            GuardrailAuditIdentity.Fields fields = identity.resolve();

            assertThat(fields.conversationId()).isEqualTo("conv-1");
            assertThat(fields.tenantId()).isEqualTo("tenant-a");
            assertThat(fields.taskId()).isEqualTo("task-9");
            assertThat(fields.traceId()).isEmpty();
        }
    }

    @Test
    void theIdentityIsFoundOnAThreadOtherThanTheEntry() throws Exception {
        // agent-core 把循环挪到自己的任务线程和流式线程上执行，绑在入口线程上的内容在那里不可见。
        SessionGuardrailAuditIdentity identity = new SessionGuardrailAuditIdentity(null);

        try (var scope = GuardrailAuditScope.open(request("conv-x", "tenant-x", "task-x"))) {
            GuardrailAuditIdentity.Fields fields = CompletableFuture.supplyAsync(() -> {
                inSession("conv-x");
                try {
                    return identity.resolve();
                } finally {
                    SessionContextHolder.clearCurrentSession();
                }
            }).get(5, TimeUnit.SECONDS);

            assertThat(fields.conversationId()).isEqualTo("conv-x");
            assertThat(fields.tenantId()).isEqualTo("tenant-x");
            assertThat(fields.taskId()).isEqualTo("task-x");
        }
    }

    @Test
    void theTraceIdentifierComesFromTheTrajectoryCarrier() {
        TraceContextCarrier carrier = TraceContextCarrier.create(60);
        carrier.put("conv-2", new TraceContextCarrier.Entry("trace-abc", false, "http", "tenant-b",
                Instant.now()));
        SessionGuardrailAuditIdentity identity = new SessionGuardrailAuditIdentity(carrier);

        try (var scope = GuardrailAuditScope.open(request("conv-2", "", ""))) {
            inSession("conv-2");
            GuardrailAuditIdentity.Fields fields = identity.resolve();

            assertThat(fields.traceId()).isEqualTo("trace-abc");
            // 请求上没有租户时回落到载体记录的那份
            assertThat(fields.tenantId()).isEqualTo("tenant-b");
        }
    }

    @Test
    void runtimeInstanceAndClientReferenceStayEmpty() {
        SessionGuardrailAuditIdentity identity = new SessionGuardrailAuditIdentity(null);

        try (var scope = GuardrailAuditScope.open(request("conv-3", "tenant-c", "task-3"))) {
            inSession("conv-3");
            GuardrailAuditIdentity.Fields fields = identity.resolve();

            assertThat(fields.runtimeId()).isEmpty();
            assertThat(fields.clientRef()).isEmpty();
        }
    }

    @Test
    void nothingIsBoundOutsideAServedRequest() {
        SessionGuardrailAuditIdentity identity = new SessionGuardrailAuditIdentity(null);

        GuardrailAuditIdentity.Fields fields = identity.resolve();

        assertThat(fields.conversationId()).isEmpty();
        assertThat(fields.tenantId()).isEmpty();
        assertThat(fields.taskId()).isEmpty();
    }

    @Test
    void closingTheScopeRestoresWhateverWasBoundBefore() {
        try (var outer = GuardrailAuditScope.open(request("conv-5", "t1", "task-1"))) {
            try (var inner = GuardrailAuditScope.open(request("conv-5", "t2", "task-2"))) {
                assertThat(GuardrailAuditScope.find("conv-5").map(Bound::taskId)).contains("task-2");
            }
            assertThat(GuardrailAuditScope.find("conv-5").map(Bound::taskId)).contains("task-1");
        }
        assertThat(GuardrailAuditScope.find("conv-5")).isEmpty();
    }

    @Test
    void conversationsDoNotSeeEachOther() {
        try (var first = GuardrailAuditScope.open(request("conv-6", "t6", "task-6"));
                var second = GuardrailAuditScope.open(request("conv-7", "t7", "task-7"))) {
            assertThat(GuardrailAuditScope.find("conv-6").map(Bound::tenantId)).contains("t6");
            assertThat(GuardrailAuditScope.find("conv-7").map(Bound::tenantId)).contains("t7");
        }
    }

    @Test
    void aClientSuppliedTaskIdOfTheWrongTypeIsIgnored() {
        ServeRequest request = request("conv-4", "tenant-d", "");
        Map<String, Object> metadata = new LinkedHashMap<>(request.getMetadata());
        metadata.put("runtime.parentTaskId", 42);
        request.setMetadata(metadata);

        try (var scope = GuardrailAuditScope.open(request)) {
            assertThat(GuardrailAuditScope.find("conv-4").map(Bound::taskId)).contains("");
        }
    }

    private static void inSession(String sessionId) {
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn(sessionId);
        SessionContextHolder.setCurrentSession(session);
    }

    private static ServeRequest request(String conversationId, String tenantId, String taskId) {
        ServeRequest request = new ServeRequest();
        request.setConversationId(conversationId);
        request.setTenantId(tenantId);
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (!taskId.isEmpty()) {
            metadata.put("runtime.parentTaskId", taskId);
        }
        request.setMetadata(metadata);
        return request;
    }
}

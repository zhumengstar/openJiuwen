/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.push;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.gateway.governance.GovernanceErrorHandler;
import com.openjiuwen.gateway.governance.GovernanceException;
import com.openjiuwen.gateway.governance.auth.AuthRule;
import com.openjiuwen.gateway.governance.auth.CredentialDirectory;
import com.openjiuwen.gateway.governance.auth.Principal;
import com.openjiuwen.gateway.governance.tenant.TenantResolver;
import com.openjiuwen.gateway.obs.AuditEvent;
import com.openjiuwen.gateway.obs.AuditSink;
import com.openjiuwen.gateway.obs.GovernanceAuditor;
import com.openjiuwen.gateway.routing.AgentCardRoute;
import com.openjiuwen.gateway.routing.FakeRdcRouteClient;
import com.openjiuwen.gateway.routing.ResolvedRoute;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Optional;

/**
 * Push-notification callback proxy contract (FEAT-011 L2 §2.10 / §4.8): G1
 * authenticates the sender (the target runtime's service credential), G2
 * resolves the credential-bound tenant (a self-reported {@code X-Tenant-Id} is
 * discarded), the destination comes only from the route chain, the body is
 * forwarded VERBATIM with status passthrough, and failures surface as 401 /
 * 413 / 503 / 502 on the flat HTTP face (never a JSON-RPC face). The
 * notification id is audit-correlation only (header first, body fallback).
 *
 * @since 0.2.0
 */
@WebMvcTest(controllers = PushNotificationCallbackController.class)
@Import({AuthRule.class, TenantResolver.class, GovernanceAuditor.class, GovernanceErrorHandler.class})
@TestPropertySource(properties = "gateway.push.callback-max-bytes=128")
class PushNotificationCallbackControllerTest {
    private static final String CALLBACK_PATH = "/a2a/push-notifications/callback/agent-9";
    private static final String NOTIFICATION_BODY =
            "{\"jsonrpc\":\"2.0\",\"id\":\"n-1\","
                    + "\"result\":{\"notificationId\":\"notif-1\","
                    + "\"status\":{\"state\":\"TASK_STATE_RUNNING\"}}}";
    private static final String CREDENTIAL = "Bearer rt-cred";

    @Autowired
    private MockMvc mvc;
    @Autowired
    private FakeRdcRouteClient rdc;
    @Autowired
    private StubCallbackForwarder forwarder;
    @Autowired
    private CapturingAuditSink auditSink;

    @TestConfiguration
    static class TestConfig {
        @Bean
        CredentialDirectory credentialDirectory() {
            return token -> "rt-cred".equals(token)
                    ? Optional.of(new Principal("principal-rt", "tenant-A"))
                    : Optional.empty();
        }

        @Bean
        CapturingAuditSink auditSink() {
            return new CapturingAuditSink();
        }

        @Bean
        FakeRdcRouteClient rdcRouteClient() {
            return new FakeRdcRouteClient();
        }

        @Bean
        StubCallbackForwarder callbackRuntimeForwarder() {
            return new StubCallbackForwarder();
        }
    }

    /** Stub transport: records the forward arguments, returns a fixed passthrough answer. */
    static class StubCallbackForwarder extends CallbackRuntimeForwarder {
        String lastUrl;
        String lastAuthorization;
        String lastNotificationId;
        String lastBody;
        GovernanceException failure;
        int respondStatus = 200;
        String respondBody = "{\"received\":true}";

        StubCallbackForwarder() {
            super(1000L);
        }

        @Override
        public ForwardResult forward(String url, String authorization, String notificationId, String body) {
            if (failure != null) {
                throw failure;
            }
            this.lastUrl = url;
            this.lastAuthorization = authorization;
            this.lastNotificationId = notificationId;
            this.lastBody = body;
            return new ForwardResult(respondStatus, respondBody);
        }
    }

    static class CapturingAuditSink implements AuditSink {
        final List<AuditEvent> events = new java.util.ArrayList<>();

        @Override
        public void record(AuditEvent event) {
            events.add(event);
        }
    }

    @BeforeEach
    void resetState() {
        auditSink.events.clear();
        rdc.setCandidates(List.of(new AgentCardRoute("h1")));
        rdc.setResolved(new ResolvedRoute("http://rt-A:8000"));
        rdc.setSearchFails(false);
        rdc.reset();
        forwarder.lastUrl = null;
        forwarder.lastAuthorization = null;
        forwarder.lastNotificationId = null;
        forwarder.lastBody = null;
        forwarder.failure = null;
        forwarder.respondStatus = 200;
        forwarder.respondBody = "{\"received\":true}";
    }

    @Test
    void notificationForwardedVerbatimToOwnerRuntimeWithHeaders() throws Exception {
        mvc.perform(post(CALLBACK_PATH).header("Authorization", CREDENTIAL)
                        .header("X-A2A-Notification-Id", "notif-1")
                        .contentType(MediaType.APPLICATION_JSON).content(NOTIFICATION_BODY))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"received\":true}"));
        assertThat(forwarder.lastUrl)
                .as("destination = route-chain endpoint + the same callback path")
                .isEqualTo("http://rt-A:8000/a2a/push-notifications/callback/agent-9");
        assertThat(forwarder.lastBody).isEqualTo(NOTIFICATION_BODY);
        assertThat(forwarder.lastAuthorization).isEqualTo(CREDENTIAL);
        assertThat(forwarder.lastNotificationId).isEqualTo("notif-1");
    }

    @Test
    void runtimeStatusAndBodyPassThrough() throws Exception {
        forwarder.respondStatus = 409;
        forwarder.respondBody = "{\"error\":\"duplicate notification\"}";
        mvc.perform(post(CALLBACK_PATH).header("Authorization", CREDENTIAL)
                        .contentType(MediaType.APPLICATION_JSON).content(NOTIFICATION_BODY))
                .andExpect(status().isConflict())
                .andExpect(content().json("{\"error\":\"duplicate notification\"}"));
    }

    @Test
    void selfReportedTenantHeaderIsDiscarded() throws Exception {
        mvc.perform(post(CALLBACK_PATH).header("Authorization", CREDENTIAL)
                        .header("X-Tenant-Id", "tenant-B")
                        .contentType(MediaType.APPLICATION_JSON).content(NOTIFICATION_BODY))
                .andExpect(status().isOk());
        assertThat(rdc.lastTenantId())
                .as("G2 is credential-bound; the self-reported header never selects the route")
                .isEqualTo("tenant-A");
    }

    @Test
    void missingCredentialRejected401() throws Exception {
        mvc.perform(post(CALLBACK_PATH).contentType(MediaType.APPLICATION_JSON).content(NOTIFICATION_BODY))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_MISSING"));
        assertThat(forwarder.lastUrl).isNull();
        assertThat(auditSink.events)
                .anySatisfy(event -> {
                    assertThat(event.outcome()).isEqualTo(AuditEvent.Outcome.REJECTED);
                    assertThat(event.code()).isEqualTo("AUTH_MISSING");
                    assertThat(event.callbackStage()).isEqualTo("REJECTED");
                    assertThat(event.pathAgentId()).isEqualTo("agent-9");
                });
    }

    @Test
    void oversizedBodyRejected413() throws Exception {
        String oversized = NOTIFICATION_BODY + "\"" + "x".repeat(200) + "\"";
        mvc.perform(post(CALLBACK_PATH).header("Authorization", CREDENTIAL)
                        .contentType(MediaType.APPLICATION_JSON).content(oversized))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.code").value("PAYLOAD_TOO_LARGE"));
        assertThat(forwarder.lastUrl).isNull();
    }

    @Test
    void noCandidatesReturns503RouteNoCandidates() throws Exception {
        rdc.setCandidates(List.of());
        mvc.perform(post(CALLBACK_PATH).header("Authorization", CREDENTIAL)
                        .contentType(MediaType.APPLICATION_JSON).content(NOTIFICATION_BODY))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("ROUTE_NO_CANDIDATES"));
        assertThat(forwarder.lastUrl).isNull();
    }

    @Test
    void searchFailureReturns503RdcUnavailable() throws Exception {
        rdc.setSearchFails(true);
        mvc.perform(post(CALLBACK_PATH).header("Authorization", CREDENTIAL)
                        .contentType(MediaType.APPLICATION_JSON).content(NOTIFICATION_BODY))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("RDC_UNAVAILABLE"));
    }

    @Test
    void resolveFailureReturns503RouteResolveFailed() throws Exception {
        rdc.setResolved(null);
        mvc.perform(post(CALLBACK_PATH).header("Authorization", CREDENTIAL)
                        .contentType(MediaType.APPLICATION_JSON).content(NOTIFICATION_BODY))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("ROUTE_RESOLVE_FAILED"));
    }

    @Test
    void transportFailureReturns502ForwardFailed() throws Exception {
        forwarder.failure = new GovernanceException(HttpStatus.BAD_GATEWAY, "FORWARD_FAILED",
                "Callback forward to the caller runtime failed");
        mvc.perform(post(CALLBACK_PATH).header("Authorization", CREDENTIAL)
                        .contentType(MediaType.APPLICATION_JSON).content(NOTIFICATION_BODY))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("FORWARD_FAILED"));
        assertThat(auditSink.events)
                .anySatisfy(event -> {
                    assertThat(event.outcome()).isEqualTo(AuditEvent.Outcome.REJECTED);
                    assertThat(event.callbackStage()).isEqualTo("FORWARD_FAILED");
                    assertThat(event.code()).isEqualTo("FORWARD_FAILED");
                });
    }

    @Test
    void bodyNotificationIdUsedForAuditOnlyWhenHeaderAbsent() throws Exception {
        MvcResult res = mvc.perform(post(CALLBACK_PATH).header("Authorization", CREDENTIAL)
                        .contentType(MediaType.APPLICATION_JSON).content(NOTIFICATION_BODY))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(res.getResponse().getContentAsString()).isEqualTo("{\"received\":true}");
        // body root.result.notificationId feeds the audit; the forward relays the
        // (absent) header only — the body itself is never rewritten from this read
        assertThat(forwarder.lastBody).isEqualTo(NOTIFICATION_BODY);
        assertThat(forwarder.lastNotificationId).isNull();
        assertThat(auditSink.events)
                .anySatisfy(event -> {
                    assertThat(event.notificationId()).isEqualTo("notif-1");
                    assertThat(event.callbackStage()).isEqualTo("FORWARDED");
                    assertThat(event.outcome()).isEqualTo(AuditEvent.Outcome.PASSED);
                });
    }
}

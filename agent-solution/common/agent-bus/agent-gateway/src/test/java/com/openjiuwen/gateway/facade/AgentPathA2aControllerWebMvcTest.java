/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.gateway.direct.FakeAgentRuntimeClient;
import com.openjiuwen.gateway.governance.GovernanceErrorHandler;
import com.openjiuwen.gateway.governance.GovernancePipeline;
import com.openjiuwen.gateway.governance.auth.AuthRule;
import com.openjiuwen.gateway.governance.auth.CredentialDirectory;
import com.openjiuwen.gateway.governance.auth.Principal;
import com.openjiuwen.gateway.governance.idempotency.IdempotencyRule;
import com.openjiuwen.gateway.governance.tenant.TenantResolver;
import com.openjiuwen.gateway.governance.validate.ParamValidator;
import com.openjiuwen.gateway.obs.AuditEvent;
import com.openjiuwen.gateway.obs.AuditSink;
import com.openjiuwen.gateway.obs.GovernanceAuditor;
import com.openjiuwen.gateway.path.PathSelector;
import com.openjiuwen.gateway.routing.AgentCardRoute;
import com.openjiuwen.gateway.routing.FakeRdcRouteClient;
import com.openjiuwen.gateway.routing.ResolvedRoute;
import com.openjiuwen.gateway.routing.Router;
import com.openjiuwen.gateway.routing.InMemoryOwnerIndex;
import com.openjiuwen.gateway.sse.SseBridge;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Optional;

/**
 * Path-entry facade contract (FEAT-011 L2 §3.8 / §4.1 / §7.3): {@code POST
 * /a2a/agents/{agentId}} runs the same G1→G4 + dispatch family as the root
 * entry with the agentId taken from the path segment, and renders its
 * governance / front errors on the STANDARD JSON-RPC face (dual error face,
 * D3=c) — HTTP 200 + {@code JsonRpcError} echoing the request id, with
 * {@code error.data.code} keeping the stable code and {@code error.data.traceId}
 * the trace. A {@code metadata.agentId} contradicting the path segment is
 * rejected (VALIDATION_AGENT_ID); a matching or absent declaration passes.
 *
 * @since 0.2.0
 */
@WebMvcTest(controllers = AgentPathA2aController.class)
@Import({AuthRule.class, TenantResolver.class, ParamValidator.class, IdempotencyRule.class,
        GovernanceAuditor.class, GovernanceErrorHandler.class, GovernancePipeline.class, A2aDispatcher.class,
        Router.class, InMemoryOwnerIndex.class,
        SseBridge.class, PathSelector.class})
class AgentPathA2aControllerWebMvcTest {
    private static final String CREATE_PATH_BODY =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"mp-1\",\"parts\":[{\"text\":\"hi\"}]}}}";
    private static final String CREATE_CONFLICT_BODY =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"mp-2\",\"parts\":[{\"text\":\"hi\"}]},"
                    + "\"metadata\":{\"agentId\":\"agent-other\"}}}";
    private static final String CREATE_MATCHING_BODY =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"mp-3\",\"parts\":[{\"text\":\"hi\"}]},"
                    + "\"metadata\":{\"agentId\":\"agent-9\"}}}";
    private static final String BAD_METHOD_BODY =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"message/send\","
                    + "\"params\":{\"message\":{\"messageId\":\"mp-4\",\"parts\":[{\"text\":\"hi\"}]}}}";
    private static final String CREATE_RESPONSE =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"id\":\"task-9\"}}";

    @Autowired
    private MockMvc mvc;
    @Autowired
    private FakeRdcRouteClient rdc;
    @Autowired
    private FakeAgentRuntimeClient runtime;
    @Autowired
    private CapturingAuditSink auditSink;
    @Autowired
    private IdempotencyRule idempotencyRule;

    @TestConfiguration
    static class TestConfig {
        @Bean
        CredentialDirectory credentialDirectory() {
            return token -> "bound-token".equals(token)
                    ? Optional.of(new Principal("principal-1", "tenant-1"))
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
        FakeAgentRuntimeClient agentRuntimeClient() {
            return new FakeAgentRuntimeClient();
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
        idempotencyRule.clear();
        rdc.setCandidates(List.of(new AgentCardRoute("h1")));
        rdc.setResolved(new ResolvedRoute("http://rt-A:8000"));
        rdc.reset();
        runtime.setResponse(CREATE_RESPONSE);
        runtime.reset();
    }

    @Test
    void pathCreateForwardsToRuntimeAndReturnsResult() throws Exception {
        // agentId comes from the path segment; no metadata.agentId needed.
        MvcResult res = mvc.perform(post("/a2a/agents/agent-9").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(CREATE_PATH_BODY))
                .andExpect(status().isOk())
                .andExpect(content().json(CREATE_RESPONSE))
                .andReturn();
        assertThat(res.getResponse().getContentAsString()).contains("task-9");
        assertThat(runtime.lastEndpoint())
                .as("path create must forward to the resolved runtime")
                .isEqualTo("http://rt-A:8000");
    }

    @Test
    void pathCreateWithMatchingMetadataAgentIdPasses() throws Exception {
        mvc.perform(post("/a2a/agents/agent-9").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(CREATE_MATCHING_BODY))
                .andExpect(status().isOk())
                .andExpect(content().json(CREATE_RESPONSE));
        assertThat(runtime.lastEndpoint()).isEqualTo("http://rt-A:8000");
    }

    @Test
    void conflictingMetadataAgentIdRendersStandardFace32602() throws Exception {
        // §5.3 consistency: metadata.agentId contradicting the path segment →
        // VALIDATION_AGENT_ID on the standard face (HTTP 200 + -32602 + id echo).
        mvc.perform(post("/a2a/agents/agent-9").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(CREATE_CONFLICT_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jsonrpc").value("2.0"))
                .andExpect(jsonPath("$.id").value("1"))
                .andExpect(jsonPath("$.error.code").value(-32602))
                .andExpect(jsonPath("$.error.data.code").value("VALIDATION_AGENT_ID"))
                .andExpect(jsonPath("$.error.data.traceId").isNotEmpty());
        assertThat(runtime.lastEndpoint())
                .as("a rejected request must never reach the runtime")
                .isNull();
    }

    @Test
    void missingCredentialRendersStandardFace32600() throws Exception {
        // G1 on the path entry → AUTH_MISSING mapped to -32600; the request id was
        // not yet captured (G3 runs later) so the envelope id is null.
        mvc.perform(post("/a2a/agents/agent-9")
                        .contentType(MediaType.APPLICATION_JSON).content(CREATE_PATH_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.error.code").value(-32600))
                .andExpect(jsonPath("$.error.data.code").value("AUTH_MISSING"))
                .andExpect(jsonPath("$.error.data.retryable").value(false))
                .andExpect(jsonPath("$.id").value(Matchers.nullValue()));
        assertThat(runtime.lastEndpoint()).isNull();
    }

    @Test
    void nonWhitelistedMethodRendersStandardFace32601() throws Exception {
        mvc.perform(post("/a2a/agents/agent-9").header("Authorization", "Bearer bound-token")
                        .contentType(MediaType.APPLICATION_JSON).content(BAD_METHOD_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.error.code").value(-32601))
                .andExpect(jsonPath("$.error.data.code").value("VALIDATION_METHOD"));
        assertThat(runtime.lastEndpoint()).isNull();
    }

    @Test
    void rejectedPathCreateIsAuditedWithRejectStageAndPathAgentId() throws Exception {
        mvc.perform(post("/a2a/agents/agent-9")
                        .contentType(MediaType.APPLICATION_JSON).content(CREATE_PATH_BODY))
                .andExpect(status().isOk());
        assertThat(auditSink.events).isNotEmpty();
        assertThat(auditSink.events)
                .anySatisfy(event -> {
                    assertThat(event.outcome()).isEqualTo(AuditEvent.Outcome.REJECTED);
                    assertThat(event.rejectStage()).isEqualTo("G1");
                    assertThat(event.code()).isEqualTo("AUTH_MISSING");
                    assertThat(event.pathAgentId()).isEqualTo("agent-9");
                });
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.gateway.routing.AgentCardNotFoundException;
import com.openjiuwen.gateway.discovery.AgentCardRewriter;
import com.openjiuwen.gateway.governance.GovernanceErrorHandler;
import com.openjiuwen.gateway.governance.auth.AuthRule;
import com.openjiuwen.gateway.governance.auth.CredentialDirectory;
import com.openjiuwen.gateway.governance.auth.Principal;
import com.openjiuwen.gateway.obs.AuditEvent;
import com.openjiuwen.gateway.obs.AuditSink;
import com.openjiuwen.gateway.obs.GovernanceAuditor;
import com.openjiuwen.gateway.routing.FakeRdcRouteClient;
import com.openjiuwen.gateway.routing.RouteResolutionException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Optional;

/**
 * Discovery endpoint contract (FEAT-011 L2 §2.9 / §4.7): {@code GET
 * /a2a/agents/{agentId}/.well-known/agent-card.json} serves the registry card
 * with every JSONRPC transport url rewritten to the gateway path entry
 * ({@code gateway.public-base-url}), leaves non-JSONRPC interfaces and all
 * other fields untouched, pulls anonymously by default, and surfaces a missing
 * card as the same-shape 404 without an existence hint (anti-enumeration).
 *
 * @since 0.2.0
 */
@WebMvcTest(controllers = AgentCardDiscoveryController.class)
@Import({AgentCardRewriter.class, GovernanceAuditor.class, GovernanceErrorHandler.class, AuthRule.class})
@TestPropertySource(properties = "gateway.public-base-url=http://gw.example:8080")
class AgentCardDiscoveryControllerTest {
    private static final String REGISTERED_CARD =
            "{\"name\":\"weather-agent\",\"version\":\"1.0.0\","
                    + "\"url\":\"http://rt-internal:8000\","
                    + "\"interfaces\":["
                    + "{\"url\":\"http://rt-internal:8000\",\"transport\":\"JSONRPC\"},"
                    + "{\"url\":\"http://rt-internal:50051\",\"transport\":\"GRPC\"}],"
                    + "\"additionalInterfaces\":[{\"url\":\"http://rt-internal:9000\"}],"
                    + "\"capabilities\":{\"streaming\":true}}";
    private static final String DISCOVERY_PATH = "/a2a/agents/agent-9/.well-known/agent-card.json";
    private static final String GATEWAY_URL = "http://gw.example:8080/a2a/agents/agent-9";

    @Autowired
    private MockMvc mvc;
    @Autowired
    private FakeRdcRouteClient rdc;
    @Autowired
    private CapturingAuditSink auditSink;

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
        rdc.setAgentCard(REGISTERED_CARD);
        rdc.setCardThrowable(null);
        rdc.reset();
    }

    @Test
    void cardIsServedWithRewrittenGatewayUrlsAndPassthroughFields() throws Exception {
        mvc.perform(get(DISCOVERY_PATH))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.name").value("weather-agent"))
                .andExpect(jsonPath("$.url").value(GATEWAY_URL))
                .andExpect(jsonPath("$.interfaces[0].url").value(GATEWAY_URL))
                .andExpect(jsonPath("$.interfaces[1].url").value("http://rt-internal:50051"))
                .andExpect(jsonPath("$.additionalInterfaces[0].url").value(GATEWAY_URL))
                .andExpect(jsonPath("$.capabilities.streaming").value(true));
        assertThat(rdc.lastCardAgentId()).isEqualTo("agent-9");
    }

    @Test
    void successfulPullIsAuditedAsPassedWithPathAgentId() throws Exception {
        mvc.perform(get(DISCOVERY_PATH)).andExpect(status().isOk());
        assertThat(auditSink.events).hasSize(1);
        AuditEvent event = auditSink.events.get(0);
        assertThat(event.outcome()).isEqualTo(AuditEvent.Outcome.PASSED);
        assertThat(event.pathAgentId()).isEqualTo("agent-9");
        assertThat(event.rejectStage()).isNull();
    }

    @Test
    void missingCardReturnsSameShape404WithoutExistenceHint() throws Exception {
        rdc.setCardThrowable(new AgentCardNotFoundException("agent-999 not registered"));
        mvc.perform(get("/a2a/agents/agent-999/.well-known/agent-card.json"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("AGENT_CARD_NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("Agent card is not available"));
        String body = mvc.perform(get("/a2a/agents/agent-999/.well-known/agent-card.json"))
                .andReturn().getResponse().getContentAsString();
        assertThat(body)
                .as("the 404 body must not hint whether the agent exists")
                .doesNotContain("agent-999", "not registered");
    }

    @Test
    void registryFailureReturns503RdcUnavailable() throws Exception {
        rdc.setCardThrowable(new RouteResolutionException("rdc down"));
        mvc.perform(get(DISCOVERY_PATH))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("RDC_UNAVAILABLE"))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
    }

    @Test
    void anonymousPullByDefault() throws Exception {
        // gateway.discovery.auth-required defaults to false: standard SDK pulls
        // carry no gateway credential — the request must still succeed.
        mvc.perform(get(DISCOVERY_PATH).header("Authorization", "Bearer wrong-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").value(GATEWAY_URL));
    }
}

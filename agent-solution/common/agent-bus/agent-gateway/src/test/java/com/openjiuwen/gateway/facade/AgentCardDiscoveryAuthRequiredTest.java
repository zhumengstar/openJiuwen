/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.facade;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.gateway.discovery.AgentCardRewriter;
import com.openjiuwen.gateway.governance.GovernanceErrorHandler;
import com.openjiuwen.gateway.governance.auth.AuthRule;
import com.openjiuwen.gateway.governance.auth.CredentialDirectory;
import com.openjiuwen.gateway.governance.auth.Principal;
import com.openjiuwen.gateway.obs.AuditSink;
import com.openjiuwen.gateway.obs.GovernanceAuditor;
import com.openjiuwen.gateway.routing.FakeRdcRouteClient;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Optional;

/**
 * Discovery endpoint with G1 enforced ({@code gateway.discovery.auth-required=true},
 * FEAT-011 L2 §2.9 G1-optional toggle): an anonymous / invalid pull is rejected
 * 401 AUTH_* on the flat face; a valid credential serves the rewritten card.
 *
 * @since 0.2.0
 */
@WebMvcTest(controllers = AgentCardDiscoveryController.class)
@Import({AgentCardRewriter.class, GovernanceAuditor.class, GovernanceErrorHandler.class, AuthRule.class})
@TestPropertySource(properties = {
        "gateway.public-base-url=http://gw.example:8080",
        "gateway.discovery.auth-required=true"})
class AgentCardDiscoveryAuthRequiredTest {
    private static final String REGISTERED_CARD =
            "{\"name\":\"weather-agent\",\"url\":\"http://rt-internal:8000\"}";

    @Autowired
    private MockMvc mvc;
    @Autowired
    private FakeRdcRouteClient rdc;

    @TestConfiguration
    static class TestConfig {
        @Bean
        CredentialDirectory credentialDirectory() {
            return token -> "bound-token".equals(token)
                    ? Optional.of(new Principal("principal-1", "tenant-1"))
                    : Optional.empty();
        }

        @Bean
        AuditSink auditSink() {
            return event -> {
                // no-op
            };
        }

        @Bean
        FakeRdcRouteClient rdcRouteClient() {
            return new FakeRdcRouteClient();
        }
    }

    @Test
    void anonymousPullRejected401WhenAuthRequired() throws Exception {
        rdc.setAgentCard(REGISTERED_CARD);
        mvc.perform(get("/a2a/agents/agent-9/.well-known/agent-card.json"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_MISSING"));
    }

    @Test
    void invalidCredentialRejected401WhenAuthRequired() throws Exception {
        rdc.setAgentCard(REGISTERED_CARD);
        mvc.perform(get("/a2a/agents/agent-9/.well-known/agent-card.json")
                        .header("Authorization", "Bearer wrong-token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_INVALID"));
    }

    @Test
    void validCredentialServesRewrittenCard() throws Exception {
        rdc.setAgentCard(REGISTERED_CARD);
        mvc.perform(get("/a2a/agents/agent-9/.well-known/agent-card.json")
                        .header("Authorization", "Bearer bound-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").value("http://gw.example:8080/a2a/agents/agent-9"));
    }
}

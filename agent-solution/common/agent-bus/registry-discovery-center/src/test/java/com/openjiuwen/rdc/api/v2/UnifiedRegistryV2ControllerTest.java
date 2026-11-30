/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.api.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.rdc.core.AgentListItem;
import com.openjiuwen.rdc.core.AgentListPage;
import com.openjiuwen.rdc.core.CandidateEntry;
import com.openjiuwen.rdc.core.CandidatePage;
import com.openjiuwen.rdc.core.CardObject;
import com.openjiuwen.rdc.core.HeartbeatPolicy;
import com.openjiuwen.rdc.core.HeartbeatResult;
import com.openjiuwen.rdc.core.RegisterResult;
import com.openjiuwen.rdc.core.RegistrationCommand;
import com.openjiuwen.rdc.core.RegistryApiException;
import com.openjiuwen.rdc.core.RegistryFacade;
import com.openjiuwen.rdc.core.ResolveResult;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;

/**
 * Unified API v2 HTTP contract tests (FEAT-048 L2 §2.1/§2.5): every endpoint
 * answers its documented status with the {@code {"code","message","traceId"}}
 * error shape, behind the tenant-context, authentication and rate-limit
 * filters.
 *
 * @since 0.1.0 (2026)
 */
class UnifiedRegistryV2ControllerTest {
    private static final String CARD_JSON = "{\"name\":\"agent-1\",\"version\":\"1.0\"}";

    /**
     * The wire contract: agentCardJson is a JSON-escaped string (the ext
     * client serializes its raw card JSON), never an embedded object.
     */
    private static final String A1_BODY = "{\"address\":\"10.0.0.1\",\"port\":8080,"
            + "\"agentCardJson\":\"{\\\"name\\\":\\\"agent-1\\\"}\"}";

    private RegistryFacade facade;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        facade = Mockito.mock(RegistryFacade.class);
        UnifiedRegistryV2Controller controller = new UnifiedRegistryV2Controller(facade);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiErrorMapper())
                .addFilters(new TenantContextFilter(),
                        new AuthenticationFilter(new StaticTokenAuthAdapter("test-token", null)),
                        new RateLimitGuard(false, 600))
                .build();
    }

    @Test
    void a1_registers_instance_and_answers_the_ext_response_shape() throws Exception {
        when(facade.register(any())).thenReturn(new RegisterResult("agent-1", "svc-1", "i-abc",
                new HeartbeatPolicy(10, 30), Instant.parse("2026-10-21T08:00:00Z")));

        mockMvc.perform(post("/v2/agents/{agentId}/instances", "agent-1")
                        .header(TenantContextFilter.TENANT_HEADER, "tenant-A")
                        .header(TenantContextFilter.REQUEST_ID_HEADER, "req-1")
                        .header("Authorization", "Bearer test-token")
                        .contentType("application/json")
                        .content(A1_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentId").value("agent-1"))
                .andExpect(jsonPath("$.serviceId").value("svc-1"))
                .andExpect(jsonPath("$.instanceId").value("i-abc"))
                .andExpect(jsonPath("$.heartbeat.intervalSeconds").value(10))
                .andExpect(jsonPath("$.heartbeat.ttlSeconds").value(30))
                .andExpect(jsonPath("$.registeredAt").isNotEmpty());

        org.mockito.ArgumentCaptor<com.openjiuwen.rdc.core.RegistrationCommand> captor =
                org.mockito.ArgumentCaptor.forClass(com.openjiuwen.rdc.core.RegistrationCommand.class);
        org.mockito.Mockito.verify(facade).register(captor.capture());
        com.openjiuwen.rdc.core.RegistrationCommand command = captor.getValue();
        assertThat(command.tenantId()).isEqualTo("tenant-A");
        assertThat(command.agentId()).isEqualTo("agent-1");
        assertThat(command.port()).isEqualTo(8080);
        assertThat(command.weight()).isEqualTo(RegistrationCommand.DEFAULT_WEIGHT);
        assertThat(command.maxConcurrency()).isEqualTo(RegistrationCommand.DEFAULT_MAX_CONCURRENCY);
        assertThat(command.agentCardJson()).isEqualTo("{\"name\":\"agent-1\"}");
    }

    @Test
    void a1_without_tenant_header_answers_400_invalid_argument_shape() throws Exception {
        mockMvc.perform(post("/v2/agents/{agentId}/instances", "agent-1")
                        .header("Authorization", "Bearer test-token")
                        .contentType("application/json")
                        .content(A1_BODY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"))
                .andExpect(jsonPath("$.message").isNotEmpty())
                .andExpect(jsonPath("$.traceId").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void requests_without_a_valid_token_answer_401() throws Exception {
        mockMvc.perform(get("/v2/agents", "agent-1")
                        .header(TenantContextFilter.TENANT_HEADER, "tenant-A")
                        .header("Authorization", "Bearer wrong-token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    }

    @Test
    void a1_missing_port_answers_400() throws Exception {
        mockMvc.perform(post("/v2/agents/{agentId}/instances", "agent-1")
                        .header(TenantContextFilter.TENANT_HEADER, "tenant-A")
                        .header("Authorization", "Bearer test-token")
                        .contentType("application/json")
                        .content("{\"address\":\"10.0.0.1\","
                                + "\"agentCardJson\":\"{\\\"name\\\":\\\"agent-1\\\"}\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
    }

    @Test
    void a2_heartbeat_answers_the_ext_response_shape() throws Exception {
        when(facade.heartbeat(any())).thenReturn(new HeartbeatResult("i-abc", new HeartbeatPolicy(10, 30),
                Instant.parse("2026-10-21T08:00:00Z")));

        mockMvc.perform(put("/v2/agents/{agentId}/instances/{instanceId}/heartbeat", "agent-1", "i-abc")
                        .header(TenantContextFilter.TENANT_HEADER, "tenant-A")
                        .header(TenantContextFilter.REQUEST_ID_HEADER, "req-2")
                        .header("Authorization", "Bearer test-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.instanceId").value("i-abc"))
                .andExpect(jsonPath("$.heartbeat.intervalSeconds").value(10))
                .andExpect(jsonPath("$.serverTime").isNotEmpty());
    }

    @Test
    void a2_on_unknown_instance_answers_404_re_registration_signal() throws Exception {
        when(facade.heartbeat(any())).thenThrow(RegistryApiException.instanceNotFound(
                "instance 'i-gone' is not registered; re-register via A1"));

        mockMvc.perform(put("/v2/agents/{agentId}/instances/{instanceId}/heartbeat", "agent-1", "i-gone")
                        .header(TenantContextFilter.TENANT_HEADER, "tenant-A")
                        .header("Authorization", "Bearer test-token"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("INSTANCE_NOT_FOUND"))
                .andExpect(jsonPath("$.traceId").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void a3_deregister_answers_idempotent_204_with_empty_body() throws Exception {
        mockMvc.perform(delete("/v2/agents/{agentId}/instances/{instanceId}", "agent-1", "i-abc")
                        .header(TenantContextFilter.TENANT_HEADER, "tenant-A")
                        .header("Authorization", "Bearer test-token"))
                .andExpect(status().isNoContent())
                .andExpect(jsonPath("$").doesNotExist());
    }

    @Test
    void d1_candidates_answer_the_ext_candidates_response_shape() throws Exception {
        when(facade.listCandidates(any())).thenReturn(new CandidatePage("agent-1", List.of(new CandidateEntry(
                "i-abc", "svc-1", "rh1:handle", CandidateEntry.ONLINE, 100, 10, "cn-east-1", "JIUWEN",
                "1.0.0", "2.0.0", "agent-1", new CardObject("agent-1", CARD_JSON)))));

        mockMvc.perform(get("/v2/agents/{agentId}/instances", "agent-1")
                        .header(TenantContextFilter.TENANT_HEADER, "tenant-A")
                        .header("Authorization", "Bearer test-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentId").value("agent-1"))
                .andExpect(jsonPath("$.instances[0].instanceId").value("i-abc"))
                .andExpect(jsonPath("$.instances[0].routeHandle").value("rh1:handle"))
                .andExpect(jsonPath("$.instances[0].health").value("ONLINE"))
                .andExpect(jsonPath("$.instances[0].weight").value(100))
                .andExpect(jsonPath("$.instances[0].card.name").value("agent-1"))
                .andExpect(jsonPath("$.instances[0].card.rawJson").isNotEmpty());
    }

    @Test
    void d1_unknown_agent_answers_404_agent_not_found() throws Exception {
        when(facade.listCandidates(any())).thenThrow(
                RegistryApiException.agentNotFound("agent 'agent-404' does not exist in tenant 'tenant-A'"));

        mockMvc.perform(get("/v2/agents/{agentId}/instances", "agent-404")
                        .header(TenantContextFilter.TENANT_HEADER, "tenant-A")
                        .header("Authorization", "Bearer test-token"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("AGENT_NOT_FOUND"));
    }

    @Test
    void d2_card_answers_the_ext_card_object_shape() throws Exception {
        when(facade.getCard(any())).thenReturn(new CardObject("agent-1", CARD_JSON));

        mockMvc.perform(get("/v2/agents/{agentId}/card", "agent-1")
                        .header(TenantContextFilter.TENANT_HEADER, "tenant-A")
                        .header("Authorization", "Bearer test-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("agent-1"))
                .andExpect(jsonPath("$.rawJson").value(CARD_JSON));
    }

    @Test
    void d3_agents_answer_the_ext_agent_list_page_shape() throws Exception {
        when(facade.listCards(any())).thenReturn(new AgentListPage(List.of(new AgentListItem("agent-1",
                new CardObject("agent-1", CARD_JSON))), "token-2"));

        mockMvc.perform(get("/v2/agents")
                        .header(TenantContextFilter.TENANT_HEADER, "tenant-A")
                        .header("Authorization", "Bearer test-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agents[0].agentId").value("agent-1"))
                .andExpect(jsonPath("$.continuationToken").value("token-2"));
    }

    @Test
    void d4_resolve_answers_the_ext_resolve_response_shape() throws Exception {
        when(facade.resolve(anyString(), anyString())).thenReturn(new ResolveResult("i-abc",
                "http://10.0.0.1:8080/a2a", "rk", "1.0.0", "2.0.0"));

        mockMvc.perform(post("/v2/route-handle:resolve")
                        .header(TenantContextFilter.TENANT_HEADER, "tenant-A")
                        .header("Authorization", "Bearer test-token")
                        .contentType("application/json")
                        .content("{\"routeHandle\":\"rh1:xxx.yyy\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.instanceId").value("i-abc"))
                .andExpect(jsonPath("$.endpointUrl").value("http://10.0.0.1:8080/a2a"))
                .andExpect(jsonPath("$.routeKey").value("rk"));
    }

    @Test
    void d4_foreign_tenant_handle_answers_403_tenant_mismatch() throws Exception {
        when(facade.resolve(anyString(), anyString())).thenThrow(
                RegistryApiException.tenantMismatch("route handle was not issued to tenant 'tenant-A'"));

        mockMvc.perform(post("/v2/route-handle:resolve")
                        .header(TenantContextFilter.TENANT_HEADER, "tenant-A")
                        .header("Authorization", "Bearer test-token")
                        .contentType("application/json")
                        .content("{\"routeHandle\":\"rh1:xxx.yyy\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANT_MISMATCH"));
    }

    @Test
    void s1_watch_placeholder_answers_400_capability_not_supported() throws Exception {
        mockMvc.perform(get("/v2/agents/{agentId}/instances:watch", "agent-1")
                        .header(TenantContextFilter.TENANT_HEADER, "tenant-A")
                        .header("Authorization", "Bearer test-token"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CAPABILITY_NOT_SUPPORTED"));
    }

    @Test
    void disabled_registration_path_answers_410() throws Exception {
        when(facade.register(any())).thenThrow(
                RegistryApiException.registrationDisabled("the push registration path is disabled"));

        mockMvc.perform(post("/v2/agents/{agentId}/instances", "agent-1")
                        .header(TenantContextFilter.TENANT_HEADER, "tenant-A")
                        .header("Authorization", "Bearer test-token")
                        .contentType("application/json")
                        .content(A1_BODY))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("REGISTRATION_DISABLED"));
    }

    @Test
    void backend_unavailable_answers_503() throws Exception {
        when(facade.listCards(any())).thenThrow(
                RegistryApiException.backendUnavailable("self store is unreachable"));

        mockMvc.perform(get("/v2/agents")
                        .header(TenantContextFilter.TENANT_HEADER, "tenant-A")
                        .header("Authorization", "Bearer test-token"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("BACKEND_UNAVAILABLE"));
    }

    @Test
    void error_bodies_always_carry_the_code_message_traceid_triple() throws Exception {
        when(facade.getCard(any())).thenThrow(
                RegistryApiException.agentNotFound("agent 'agent-404' has no card"));

        byte[] body = mockMvc.perform(get("/v2/agents/{agentId}/card", "agent-404")
                        .header(TenantContextFilter.TENANT_HEADER, "tenant-A")
                        .header(TenantContextFilter.REQUEST_ID_HEADER, "req-trace-42")
                        .header("Authorization", "Bearer test-token"))
                .andExpect(status().isNotFound())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        String json = new String(body, java.nio.charset.StandardCharsets.UTF_8);
        assertThat(json).contains("\"code\":\"AGENT_NOT_FOUND\"");
        assertThat(json).contains("\"message\":");
        assertThat(json).contains("\"traceId\":\"req-trace-42\"");
    }
}

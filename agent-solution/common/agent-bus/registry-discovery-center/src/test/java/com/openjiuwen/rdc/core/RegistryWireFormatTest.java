/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * Unified API v2 wire-format tests (FEAT-048 L2 §2.1/§5): the JSON property
 * names the server emits must match the ext direct-registry client DTOs
 * field-for-field — these assertions pin the contract against accidental
 * renames.
 *
 * @since 0.1.0 (2026)
 */
class RegistryWireFormatTest {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Test
    void a1_answer_serializes_the_ext_registration_response_shape() throws Exception {
        RegisterResult result = new RegisterResult("agent-1", "svc-1", "i-abc", new HeartbeatPolicy(10, 30),
                java.time.Instant.parse("2026-10-21T08:00:00Z"));

        JsonNode node = MAPPER.readTree(MAPPER.writeValueAsString(result));

        assertThat(node.fieldNames()).toIterable().containsExactlyInAnyOrder(
                "agentId", "serviceId", "instanceId", "heartbeat", "registeredAt");
        assertThat(node.get("heartbeat").get("intervalSeconds").asInt()).isEqualTo(10);
        assertThat(node.get("heartbeat").get("ttlSeconds").asInt()).isEqualTo(30);
        assertThat(node.get("registeredAt").isTextual()).isTrue();
    }

    @Test
    void a2_answer_serializes_the_ext_heartbeat_response_shape() throws Exception {
        HeartbeatResult result = new HeartbeatResult("i-abc", new HeartbeatPolicy(10, 30),
                java.time.Instant.parse("2026-10-21T08:00:00Z"));

        JsonNode node = MAPPER.readTree(MAPPER.writeValueAsString(result));

        assertThat(node.fieldNames()).toIterable().containsExactlyInAnyOrder(
                "instanceId", "heartbeat", "serverTime");
    }

    @Test
    void d1_answer_serializes_the_ext_candidates_response_shape() throws Exception {
        CandidatePage page = new CandidatePage("agent-1", List.of(new CandidateEntry(
                "i-abc", "svc-1", "rh1:handle", CandidateEntry.ONLINE, 100, 10, "cn-east-1", "JIUWEN",
                "1.0.0", "2.0.0", "agent-1", new CardObject("agent-1", "{\"name\":\"agent-1\"}"))));

        JsonNode node = MAPPER.readTree(MAPPER.writeValueAsString(page));
        JsonNode candidate = node.get("instances").get(0);

        assertThat(node.fieldNames()).toIterable().containsExactlyInAnyOrder("agentId", "instances");
        assertThat(candidate.fieldNames()).toIterable().containsExactlyInAnyOrder(
                "instanceId", "serviceId", "routeHandle", "health", "weight", "maxConcurrency", "region",
                "frameworkType", "contractVersion", "capabilityVersion", "agentName", "card");
        assertThat(candidate.get("weight").isInt()).isTrue();
        assertThat(candidate.get("maxConcurrency").isInt()).isTrue();
        assertThat(candidate.get("card").fieldNames()).toIterable().containsExactlyInAnyOrder("name", "rawJson");
    }

    @Test
    void d3_answer_serializes_the_ext_agent_list_page_shape() throws Exception {
        AgentListPage page = new AgentListPage(List.of(new AgentListItem("agent-1",
                new CardObject("agent-1", "{\"name\":\"agent-1\"}"))), "next-token");

        JsonNode node = MAPPER.readTree(MAPPER.writeValueAsString(page));

        assertThat(node.fieldNames()).toIterable().containsExactlyInAnyOrder("agents", "continuationToken");
        assertThat(node.get("agents").get(0).fieldNames()).toIterable().containsExactlyInAnyOrder(
                "agentId", "card");
    }

    @Test
    void d4_answer_serializes_the_ext_resolve_response_shape() throws Exception {
        ResolveResult result = new ResolveResult("i-abc", "http://10.0.0.1:8080/a2a", "rk", "1.0.0", "2.0.0");

        JsonNode node = MAPPER.readTree(MAPPER.writeValueAsString(result));

        assertThat(node.fieldNames()).toIterable().containsExactlyInAnyOrder(
                "instanceId", "endpointUrl", "routeKey", "contractVersion", "capabilityVersion");
    }

    @Test
    void d2_answer_serializes_the_ext_card_object_shape() throws Exception {
        CardObject card = new CardObject("agent-1", "{\"name\":\"agent-1\"}");

        JsonNode node = MAPPER.readTree(MAPPER.writeValueAsString(card));

        assertThat(node.fieldNames()).toIterable().containsExactlyInAnyOrder("name", "rawJson");
    }
}

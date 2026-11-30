/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.discovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.gateway.governance.GovernanceException;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link AgentCardRewriter} (FEAT-011 L2 §4.7): only the
 * JSONRPC transport interface urls (top-level {@code url} + interfaces /
 * additionalInterfaces) are rewritten to the gateway path entry; every other
 * field and non-JSONRPC transport passes through untouched; the rewrite is
 * idempotent; malformed registry bodies and a missing public base url surface
 * as 503 stable codes.
 *
 * @since 0.2.0
 */
class AgentCardRewriterTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String AGENT_ID = "agent-9";
    private static final String BASE = "http://gw.example:8080";
    private static final String TARGET = BASE + "/a2a/agents/" + AGENT_ID;

    private final AgentCardRewriter rewriter = new AgentCardRewriter(BASE);

    private static JsonNode parse(String json) throws Exception {
        return MAPPER.readTree(json);
    }

    @Test
    void rewritesTopLevelUrlAndJsonRpcInterfaces() throws Exception {
        String card = "{\"url\":\"http://rt:8000\","
                + "\"interfaces\":[{\"url\":\"http://rt:8000\",\"transport\":\"JSONRPC\"},"
                + "{\"url\":\"http://rt:50051\",\"transport\":\"GRPC\"}],"
                + "\"additionalInterfaces\":[{\"url\":\"http://rt:9000\"}]}";
        JsonNode out = parse(rewriter.rewrite(card, AGENT_ID));
        assertThat(out.get("url").asText()).isEqualTo(TARGET);
        assertThat(out.path("interfaces").get(0).get("url").asText()).isEqualTo(TARGET);
        assertThat(out.path("interfaces").get(1).get("url").asText()).isEqualTo("http://rt:50051");
        assertThat(out.path("additionalInterfaces").get(0).get("url").asText()).isEqualTo(TARGET);
    }

    @Test
    void missingTransportIsTreatedAsJsonRpc() throws Exception {
        String card = "{\"interfaces\":[{\"url\":\"http://rt:8000\"}]}";
        JsonNode out = parse(rewriter.rewrite(card, AGENT_ID));
        assertThat(out.path("interfaces").get(0).get("url").asText()).isEqualTo(TARGET);
    }

    @Test
    void lowercaseJsonRpcTransportIsRewritten() throws Exception {
        String card = "{\"interfaces\":[{\"url\":\"http://rt:8000\",\"transport\":\"jsonrpc\"}]}";
        JsonNode out = parse(rewriter.rewrite(card, AGENT_ID));
        assertThat(out.path("interfaces").get(0).get("url").asText()).isEqualTo(TARGET);
    }

    @Test
    void nonJsonRpcInterfacesAndOtherFieldsPassThrough() throws Exception {
        String card = "{\"name\":\"a\",\"description\":\"d\",\"version\":\"1.0\","
                + "\"url\":\"http://rt:8000\",\"transport\":\"GRPC\","
                + "\"capabilities\":{\"streaming\":true},"
                + "\"interfaces\":[{\"url\":\"http://rt:9000\",\"transport\":\"HTTP\"}]}";
        JsonNode out = parse(rewriter.rewrite(card, AGENT_ID));
        assertThat(out.get("name").asText()).isEqualTo("a");
        assertThat(out.get("description").asText()).isEqualTo("d");
        assertThat(out.get("version").asText()).isEqualTo("1.0");
        assertThat(out.get("transport").asText()).isEqualTo("GRPC");
        assertThat(out.get("url").asText()).isEqualTo(TARGET);
        assertThat(out.path("interfaces").get(0).get("url").asText()).isEqualTo("http://rt:9000");
        assertThat(out.path("capabilities").get("streaming").asBoolean()).isTrue();
    }

    @Test
    void missingUrlFieldsStayAbsentAndBlankUrlsPassThrough() throws Exception {
        // additive-free rewrite: an absent url is never added; a blank url is kept
        // as-is (untouched), never removed or filled.
        String card = "{\"interfaces\":[{\"transport\":\"JSONRPC\"},{\"url\":\"\",\"transport\":\"JSONRPC\"}]}";
        JsonNode out = parse(rewriter.rewrite(card, AGENT_ID));
        assertThat(out.has("url")).isFalse();
        assertThat(out.path("interfaces").get(0).has("url")).isFalse();
        assertThat(out.path("interfaces").get(1).get("url").asText()).isEmpty();
    }

    @Test
    void rewriteIsIdempotent() throws Exception {
        String card = "{\"url\":\"http://rt:8000\","
                + "\"interfaces\":[{\"url\":\"http://rt:8000\",\"transport\":\"JSONRPC\"}]}";
        String once = rewriter.rewrite(card, AGENT_ID);
        String twice = rewriter.rewrite(once, AGENT_ID);
        assertThat(twice).isEqualTo(once);
        JsonNode out = parse(twice);
        assertThat(out.get("url").asText()).isEqualTo(TARGET);
    }

    @Test
    void trailingSlashInBaseIsStripped() throws Exception {
        AgentCardRewriter slashed = new AgentCardRewriter(BASE + "/");
        JsonNode out = parse(slashed.rewrite("{\"url\":\"http://rt:8000\"}", AGENT_ID));
        assertThat(out.get("url").asText()).isEqualTo(TARGET);
    }

    @Test
    void missingPublicBaseUrlThrows503DiscoveryUnavailable() {
        AgentCardRewriter unconfigured = new AgentCardRewriter("");
        Throwable thrown = catchThrowable(() -> unconfigured.rewrite("{\"url\":\"http://rt:8000\"}", AGENT_ID));
        assertThat(thrown).isInstanceOfSatisfying(GovernanceException.class, ge -> {
            assertThat(ge.code()).isEqualTo("DISCOVERY_UNAVAILABLE");
            assertThat(ge.httpStatus().value()).isEqualTo(503);
        });
    }

    @Test
    void invalidRegistryJsonThrows503RdcUnavailable() {
        Throwable thrown = catchThrowable(() -> rewriter.rewrite("{not json", AGENT_ID));
        assertThat(thrown).isInstanceOfSatisfying(GovernanceException.class,
                ge -> assertThat(ge.code()).isEqualTo("RDC_UNAVAILABLE"));
    }

    @Test
    void nonObjectRegistryBodyThrows503RdcUnavailable() {
        Throwable thrown = catchThrowable(() -> rewriter.rewrite("[1,2,3]", AGENT_ID));
        assertThat(thrown).isInstanceOfSatisfying(GovernanceException.class,
                ge -> assertThat(ge.code()).isEqualTo("RDC_UNAVAILABLE"));
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.studio.dsl.extractor.ExtractorEngine;
import com.openjiuwen.studio.dsl.extractor.ExtractorLlmExtractor;
import com.openjiuwen.studio.dsl.util.StudioModelConfigs;
import com.openjiuwen.studio.dsl.util.StudioSessionModelMaps;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Execution-path wiring: applyToAgentSession → session chain → consumers see model_map.
 *
 * @since 0.1.1
 */
class ModelMapConsumerWiringTest {
    @Test
    void applyMergesModelMapWithoutWipingSiblingLlmExtraConfigs() {
        com.openjiuwen.core.session.AgentSession agent =
                new com.openjiuwen.core.session.AgentSession("merge-sess", null, null);
        Map<String, Object> existingExtra = new LinkedHashMap<>();
        existingExtra.put("keep_me", "yes");
        existingExtra.put(IrModelMapping.SESSION_MODEL_MAP_KEY, Map.of("old", Map.of()));
        agent.updateState(Map.of(IrModelMapping.SESSION_LLM_EXTRA_CONFIGS_KEY, existingExtra));
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(Set.of("gpt-x"), "https://canary.local", "k");
        mapping.applyToAgentSession(agent);

        @SuppressWarnings("unchecked")
        Map<String, Object> extra =
                (Map<String, Object>) agent.getState(IrModelMapping.SESSION_LLM_EXTRA_CONFIGS_KEY);
        assertThat(extra).containsEntry("keep_me", "yes");
        @SuppressWarnings("unchecked")
        Map<String, Object> modelMap =
                (Map<String, Object>) extra.get(IrModelMapping.SESSION_MODEL_MAP_KEY);
        assertThat(modelMap).containsKey("old").containsKey("gpt-x");
    }

    @Test
    void extractorInitResolvesAgentFallbackIntoModelClient() {
        com.openjiuwen.core.session.AgentSession agent =
                new com.openjiuwen.core.session.AgentSession("ex-sess", null, null);
        IrModelMapping.filledPlaceholders(Set.of("ext-model"), "https://extract.canary", "ek")
                .applyToAgentSession(agent);
        WorkflowSession workflow =
                new WorkflowSession(
                        "wf",
                        agent.getInner(),
                        agent.getSessionId(),
                        InMemoryState.create(),
                        null);
        NodeSessionApi nodeSession =
                new NodeSessionApi(new NodeSession(workflow, "ex1", "jiuwen.extractor"));

        Map<String, Object> conf = extractorConf("ext-model");
        ExtractorEngine engine = new ExtractorEngine("ex1");
        engine.init(conf, nodeSession);

        Map<String, Object> modelMap = StudioSessionModelMaps.resolveModelMap(nodeSession);
        ModelClientConfig client =
                StudioModelConfigs.resolveClient(
                        "ext-model", "openai", Map.of(), modelMap, IllegalStateException::new);
        assertThat(client.getApiBase()).isEqualTo("https://extract.canary");
        assertThat(client.getApiKey()).isEqualTo("ek");

        ExtractorLlmExtractor.ModelInvoker wired =
                ExtractorLlmExtractor.createDefaultInvoker(
                        com.openjiuwen.studio.dsl.extractor.ExtractorConfig.fromNodeConfigs(conf),
                        modelMap);
        assertThat(wired).isNotNull();
    }

    @Test
    void llmResolveClientUsesAgentMappedEndpointWhenExtensionEmpty() {
        com.openjiuwen.core.session.AgentSession agent =
                new com.openjiuwen.core.session.AgentSession("llm-sess", null, null);
        IrModelMapping.filledPlaceholders(Set.of("llm-m"), "https://llm.canary", "lk")
                .applyToAgentSession(agent);
        WorkflowSession workflow =
                new WorkflowSession(
                        "wf",
                        agent.getInner(),
                        agent.getSessionId(),
                        InMemoryState.create(),
                        null);
        NodeSessionApi nodeSession =
                new NodeSessionApi(new NodeSession(workflow, "llm1", "jiuwen.LLMComponent"));

        Map<String, Object> modelMap = StudioSessionModelMaps.resolveModelMap(nodeSession);
        ModelClientConfig client =
                StudioModelConfigs.resolveClient(
                        "llm-m", "openai", Map.of(), modelMap, IllegalStateException::new);
        assertThat(client.getApiBase()).isEqualTo("https://llm.canary");
        assertThat(client.getApiKey()).isEqualTo("lk");
        assertThat(nodeSession.getGlobalState(IrModelMapping.SESSION_LLM_EXTRA_CONFIGS_KEY)).isNull();
    }

    @Test
    void extensionCustomHeadersFlowIntoClientConfig() {
        ModelClientConfig client =
                StudioModelConfigs.resolveClient(
                        "ext-hdr-model",
                        "openai",
                        Map.of(
                                "api_key",
                                "ek",
                                "api_base",
                                "https://extract.canary",
                                "custom_headers",
                                Map.of("user_id", "u-123")),
                        Map.of(),
                        IllegalStateException::new);
        assertThat(client.getHeaders()).containsEntry("user_id", "u-123");
    }

    @Test
    void modelMapCustomHeadersFlowIntoClientConfig() {
        Map<String, Object> modelMap =
                Map.of(
                        "map-hdr-model",
                        Map.of(
                                "api_key",
                                "mk",
                                "api_base",
                                "https://map.canary",
                                "custom_headers",
                                Map.of("user_id", "u-456", "x-tenant", "t-1")));
        ModelClientConfig client =
                StudioModelConfigs.resolveClient(
                        "map-hdr-model", "openai", Map.of(), modelMap, IllegalStateException::new);
        assertThat(client.getHeaders())
                .containsEntry("user_id", "u-456")
                .containsEntry("x-tenant", "t-1");
    }

    @Test
    void noCustomHeadersMeansNoHeadersConfigured() {
        ModelClientConfig client =
                StudioModelConfigs.resolveClient(
                        "plain-model",
                        "openai",
                        Map.of("api_key", "ek", "api_base", "https://plain.canary"),
                        Map.of(),
                        IllegalStateException::new);
        assertThat(client.getHeaders()).isEmpty();
    }

    @Test
    void irModelMappingJsonRoundTripsCustomHeaders() throws Exception {
        byte[] json =
                """
                {
                  "models": {
                    "hdr-m": {
                      "endpoint": "https://m.canary",
                      "apiKey": "k",
                      "custom_headers": {"user_id": "u-789", "x-tenant": "t-9"}
                    }
                  }
                }
                """
                        .getBytes(StandardCharsets.UTF_8);
        IrModelMapping mapping = IrModelMapping.fromJsonBytes(json);
        Map<String, Object> sessionMap = mapping.toSessionModelMap();
        @SuppressWarnings("unchecked")
        Map<String, Object> row = (Map<String, Object>) sessionMap.get("hdr-m");
        assertThat(row).containsKey("custom_headers");
        assertThat(row.get("custom_headers"))
                .isEqualTo(Map.of("user_id", "u-789", "x-tenant", "t-9"));
        assertThat(mapping.models().get("hdr-m").headers())
                .containsEntry("user_id", "u-789");
    }

    @Test
    void outboundRequestCarriesConfiguredCustomHeaders() throws Exception {
        ConcurrentLinkedQueue<String> seenUserIds = new ConcurrentLinkedQueue<>();
        HttpServer server = stubModelGateway(seenUserIds);
        try {
            String apiBase = "http://127.0.0.1:" + server.getAddress().getPort();
            invokeAgainst(
                    apiBase,
                    Map.of(
                            "api_key",
                            "sk",
                            "api_base",
                            apiBase,
                            "custom_headers",
                            Map.of("user_id", "u-wire-1")));
            assertThat(seenUserIds).containsExactly("u-wire-1");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void outboundRequestOmitsCustomHeadersWhenNotConfigured() throws Exception {
        ConcurrentLinkedQueue<String> seenUserIds = new ConcurrentLinkedQueue<>();
        HttpServer server = stubModelGateway(seenUserIds);
        try {
            String apiBase = "http://127.0.0.1:" + server.getAddress().getPort();
            invokeAgainst(apiBase, Map.of("api_key", "sk", "api_base", apiBase));
            assertThat(seenUserIds).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void bundledMappingWithoutCustomHeadersStillRequiresNoHeaderConfig() {
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(Set.of("gpt-x"), "https://canary.local", "k");
        assertThat(mapping.models().get("gpt-x").headers()).isEmpty();
    }

    /**
     * Stub OpenAI-compatible gateway recording {@code user_id} request headers; returns a canned
     * chat.completions response.
     *
     * @param seenUserIds queue receiving observed {@code user_id} header values
     * @return started server
     * @throws Exception when the stub server cannot be created
     */
    private static HttpServer stubModelGateway(ConcurrentLinkedQueue<String> seenUserIds) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    List<String> userIds = exchange.getRequestHeaders().get("user_id");
                    if (userIds != null) {
                        seenUserIds.addAll(userIds);
                    }
                    byte[] body =
                            """
                            {"id":"chatcmpl-1","object":"chat.completion","created":0,"model":"m",
                             "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},
                                         "finish_reason":"stop"}],
                             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                            """
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(body);
                    }
                });
        server.start();
        return server;
    }

    /**
     * Resolve a client from {@code extension} and invoke the model once.
     *
     * @param apiBase model gateway base URL
     * @param extension extension map passed to {@code StudioModelConfigs.resolveClient}
     * @throws Exception when the model invocation fails
     */
    private static void invokeAgainst(String apiBase, Map<String, Object> extension) throws Exception {
        ModelClientConfig client =
                StudioModelConfigs.resolveClient(
                        "stub-model", "openai", extension, Map.of(), IllegalStateException::new);
        ModelRequestConfig request =
                ModelRequestConfig.builder()
                        .modelName("stub-model")
                        .temperature(0.5)
                        .topP(0.5)
                        .build();
        new Model(client, request)
                .invoke(List.of(new UserMessage("ping")), null, null, null, null, null, null, null, null, null);
    }

    /**
     * Minimal extractor node configs for wiring tests.
     *
     * @param modelName model id present in Path A mapping
     * @return extractor configs
     */
    private static Map<String, Object> extractorConf(String modelName) {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put(
                "model",
                Map.of("modelName", modelName, "modelType", "openai", "extension", Map.of()));
        conf.put("questionContent", "q");
        conf.put("cn_fields_name", Map.of("name", "姓名"));
        return conf;
    }
}

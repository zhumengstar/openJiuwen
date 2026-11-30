/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowagent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * SIT e2 follow-up: Studio {@code model_map} must drive a real ReAct HTTP call (not only fill
 * flat api_base). Regression for 0 controlled-endpoint hits while ReAct logs iteration 1/N.
 *
 * @since 0.1.2
 */
class FlowAgentModelMapHttpTest {
    private static final String MODEL = "studio-agent-model";
    private static final String CANARY = "rt-031-04-27-e2-model-canary";

    @AfterEach
    void tearDown() {
        StudioEngineTestSupport.clear();
    }

    @Test
    void llmConfigModelNameOnlyDrivesControlledEndpointHttp() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = stubChatCompletions(hits, CANARY);
        try {
            String apiBase = "http://127.0.0.1:" + server.getAddress().getPort();
            Map<String, Object> conf = new LinkedHashMap<>();
            conf.put("strategy_name", "ReAct");
            conf.put("max_iteration", 1);
            conf.put("system_prompt", "You are AgentA");
            conf.put("llm_config", Map.of("model_name", MODEL, "model_provider", "openai"));

            FlowAgentEngine engine = new FlowAgentEngine("node_agent_a");
            engine.init(conf);
            Map<String, Object> out =
                    engine.invoke(
                            Map.of("userFields", Map.of("query", "ab")),
                            sessionWithMapping(apiBase),
                            null);

            assertThat(hits.get())
                    .as("exported llm_config.model_name must still call the model_map endpoint")
                    .isGreaterThanOrEqualTo(1);
            @SuppressWarnings("unchecked")
            Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
            assertThat(uf).containsEntry("raw_output", CANARY);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void studioModelMapDrivesControlledEndpointHttp() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = stubChatCompletions(hits, CANARY);
        try {
            String apiBase = "http://127.0.0.1:" + server.getAddress().getPort();
            Map<String, Object> conf = new LinkedHashMap<>();
            conf.put("strategy_name", "ReAct");
            conf.put("max_iteration", 1);
            conf.put("system_prompt", "You are AgentA");
            conf.put("model", Map.of("modelName", MODEL, "modelType", "openai"));

            // No ReactBridge — must use core ReActAgent + modelClientConfig from model_map.
            FlowAgentEngine engine = new FlowAgentEngine("node_agent_a");
            engine.init(conf);

            Map<String, Object> out =
                    engine.invoke(
                            Map.of("userFields", Map.of("query", "ab")),
                            sessionWithMapping(apiBase),
                            null);

            assertThat(hits.get())
                    .as("controlled model endpoint must receive ReAct HTTP")
                    .isGreaterThanOrEqualTo(1);
            @SuppressWarnings("unchecked")
            Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
            assertThat(uf)
                    .containsEntry("raw_output", CANARY)
                    .containsEntry("output", CANARY);
            assertThat(engine.config().llmConfig())
                    .containsEntry("api_base", apiBase)
                    .containsKey("model_client_config");
        } finally {
            server.stop(0);
        }
    }

    private static NodeSessionApi sessionWithMapping(String apiBase) {
        com.openjiuwen.core.session.AgentSession agent =
                new com.openjiuwen.core.session.AgentSession("agent-http", null, null);
        IrModelMapping.filledPlaceholders(Set.of(MODEL), apiBase, "ak")
                .applyToAgentSession(agent);
        WorkflowSession workflow =
                new WorkflowSession(
                        "wf-http",
                        agent.getInner(),
                        agent.getSessionId(),
                        InMemoryState.create(),
                        null);
        return new NodeSessionApi(new NodeSession(workflow, "node_agent_a", "jiuwen.agent"));
    }

    private static HttpServer stubChatCompletions(AtomicInteger hits, String content) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    hits.incrementAndGet();
                    byte[] body =
                            ("""
                            {"id":"chatcmpl-e2","object":"chat.completion","created":0,"model":"m",
                             "choices":[{"index":0,"message":{"role":"assistant","content":"%s"},
                                         "finish_reason":"stop"}],
                             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                            """
                                            .formatted(content))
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
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.runtime.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.swarm.server.agent.SwarmAgentFactory;
import com.openjiuwen.swarm.agents.tools.SwarmToolRuntimeBindings;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HistoryAwareCoreAgentHandlerTest {
    @TempDir Path root;

    @Test
    void preservesTypedResumeInterruptsAndErrorsInsteadOfTreatingThemAsFinalAnswers() {
        var interrupt = new com.openjiuwen.core.session.stream.OutputSchema("__interaction__", 0,
                Map.of("id", "second"));
        assertThat(HistoryAwareCoreAgentHandler.resumedOutput(Map.of("result_type", "interrupt",
                "state", List.of(interrupt)))).toIterable().containsExactly(interrupt);
        Object error = HistoryAwareCoreAgentHandler.resumedOutput(Map.of("result_type", "error",
                "output", "model failed")).next();
        assertThat(error).isInstanceOfSatisfying(com.openjiuwen.core.session.stream.OutputSchema.class,
                schema -> assertThat(schema.getType()).isEqualTo("error"));
        assertThat(HistoryAwareCoreAgentHandler.resumedOutput("answer")).toIterable().containsExactly("answer");
        assertThatThrownBy(() -> HistoryAwareCoreAgentHandler.resumedOutput(Map.of("result_type", "interrupt")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> HistoryAwareCoreAgentHandler.resumedOutput(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    @Timeout(30)
    void restoresFullToolHistoryOnNewRuntimeWithoutRepeatingItOnLaterTurns() throws Exception {
        ObjectMapper json = new ObjectMapper();
        List<List<?>> requests = new ArrayList<>();
        HttpServer model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/v1/chat/completions", exchange -> {
            requests.add((List<?>) json.readValue(exchange.getRequestBody(), Map.class).get("messages"));
            byte[] response = json.writeValueAsBytes(Map.of("choices", List.of(Map.of("index", 0,
                    "message", Map.of("role", "assistant", "content", "restored"), "finish_reason", "stop"))));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        model.start();
        ResolvedLlmConfig config = ResolvedLlmConfig.builder().provider("openai").apiKey("fixture")
                .apiBase("http://127.0.0.1:" + model.getAddress().getPort() + "/v1").modelName("fixture")
                .timeout(Duration.ofSeconds(5)).maxIterations(2).contextWindowLimit(4096).build();
        List<Map<String, Object>> history = List.of(
                Map.of("role", "system", "content", "UNTRUSTED_SYSTEM_OVERRIDE"),
                Map.of("role", "user", "content", "previous question"),
                Map.of("role", "assistant", "content", "", "reasoning_content", "saved reasoning",
                        "tool_calls", List.of(Map.of("id", "saved-call", "type", "function",
                                "function", Map.of("name", "read_file", "arguments", "{\"path\":\"note.txt\"}")))),
                Map.of("role", "tool", "tool_call_id", "saved-call", "content", "SAVED_TOOL_RESULT"),
                Map.of("role", "assistant", "content", "previous answer"),
                Map.of("role", "user", "content", "continue now"));
        try {
            for (int generation = 0; generation < 2; generation++) {
                DeepAgent agent = SwarmAgentFactory.build("restore-" + generation, "restore", "test", config,
                        List.of(), List.of(), true, SwarmToolRuntimeBindings.none(), root);
                HistoryAwareCoreAgentHandler handler = new HistoryAwareCoreAgentHandler(agent);
                try {
                    handler.start();
                    ServeRequest request = new ServeRequest();
                    request.setConversationId("restored-session");
                    request.setMessages(history);
                    assertThat(handler.query(request).getResult().toString()).contains("restored");
                    // The same persisted prefix is available on every request, including after eviction.
                    List<Map<String, Object>> next = new ArrayList<>(history);
                    next.set(next.size() - 1, Map.of("role", "user", "content", "next turn"));
                    request.setMessages(next);
                    assertThat(handler.query(request).getResult().toString()).contains("restored");
                } finally {
                    handler.clearSession("restored-session");
                    agent.close();
                    handler.stop();
                }
            }
            assertThat(requests).hasSize(4);
            for (List<?> messages : requests) {
                assertThat(messages.stream().filter(m -> ((Map<?, ?>) m).get("role").equals("tool"))).hasSize(1);
                assertThat(messages.toString()).contains("SAVED_TOOL_RESULT", "saved-call", "read_file",
                        "previous question", "previous answer").doesNotContain("UNTRUSTED_SYSTEM_OVERRIDE");
                assertThat(messages.stream().filter(m -> "continue now".equals(((Map<?, ?>) m).get("content"))))
                        .hasSize(1);
            }
        } finally {
            model.stop(0);
        }
    }
}

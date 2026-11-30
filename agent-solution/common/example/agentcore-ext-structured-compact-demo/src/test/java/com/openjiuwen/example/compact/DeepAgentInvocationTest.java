/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.compact;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.context.token.SimpleTokenCounter;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Real HTTP A2A/runtime/DeepAgent integration; the scripted model verifies wiring, not answer quality.
 *
 * @since 2026-10-19
 */
class DeepAgentInvocationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String QUERY = "刚才看了不少，帮我选出符合最初要求的一款，重新核对最新价格和尺寸，再告诉我其他几款为什么不合适。";

    @TempDir
    Path temp;

    private final List<JsonNode> tasks = new CopyOnWriteArrayList<>();
    private final List<JsonNode> summaries = new CopyOnWriteArrayList<>();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a2aSeedsOnceCompressesRunsToolsAndContinuesIsolatedConversations(boolean diagnostics) throws Exception {
        // Core's process-wide checkpointer survives a Spring context restart; isolate each test run's IDs.
        String conversation = "shopping-one-" + java.util.UUID.randomUUID();
        String otherConversation = "shopping-two-" + java.util.UUID.randomUUID();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::respond);
        server.start();
        try {
            Path config = writeConfig(server.getAddress().getPort());
            try (var app = SpringApplication.run(StructuredCompactDemo.class, "--server.port=0",
                    "--spring.config.import=" + config.toUri(), "--demo.workspace=" + temp.resolve("workspace"),
                    "--demo.diagnostics=" + diagnostics)) {
                int port = assertInstanceOf(WebServerApplicationContext.class, app).getWebServer().getPort();
                verifyStartup(app, port);
                var logs = new ListAppender<ILoggingEvent>();
                logs.start();
                var logger = assertInstanceOf(Logger.class, LoggerFactory.getLogger("com.openjiuwen"));
                logger.addAppender(logs);
                try {
                    verifyFirstRequest(port, conversation);
                    verifyContinuationAndIsolation(port, conversation, otherConversation);
                    verifyLogs(logs);
                    verifyDiagnostics(diagnostics);
                } finally {
                    logger.detachAppender(logs);
                    logs.stop();
                }
            }
        } finally {
            server.stop(0);
        }
    }

    private Path writeConfig(int port) throws IOException {
        Path config = temp.resolve("application-test.yml");
        Files.writeString(config, """
                openjiuwen:
                  service:
                    llm:
                      provider: OpenAI
                      api-base: http://127.0.0.1:%d
                      api-key: test-only
                      model-name: test-model
                demo:
                  compression:
                    trigger-total-tokens: 22001
                    messages-to-keep: 8
                    compression-call-max-tokens: 80000
                    identifier-limit: 25
                    min-middle-retention-ratio: 0.12
                  task-max-tokens: 2048
                  summary-max-tokens: 8000
                """.formatted(port));
        return config;
    }

    private void verifyFirstRequest(int port, String conversation) throws Exception {
        JsonNode first = send(port, conversation, QUERY);
        assertFalse(first.has("error"), first.toString());
        assertTrue(first.toString().contains("已完成工具核对"), first.toString());
        assertEquals(1, summaries.size(), "model errors immediately fall back without redundant requests");
        assertEquals(2, tasks.size());
        assertEquals(2048, tasks.get(0).path("max_tokens").asInt());
        assertEquals(8000, summaries.get(0).path("max_tokens").asInt());
        String firstInput = tasks.get(0).path("messages").toString();
        assertTrue(firstInput.contains("[Historical reference:"));
        int original = new SimpleTokenCounter().countMessages(DemoHistory.create(), "test-model");
        int after = new SimpleTokenCounter().countMessages(
                java.util.stream.StreamSupport.stream(tasks.get(0).path("messages").spliterator(), false)
                        .map(message -> new com.openjiuwen.core.foundation.llm.schema.BaseMessage(
                                message.path("role").asText(), message.path("content").asText()))
                        .toList(),
                "test-model");
        assertTrue(after < original, "the actual task-model request must shrink");
        var toolResults = tasks.get(1).path("messages");
        assertTrue(toolResults.toString().contains("2899"), "live product tool results reach the model");
        assertEquals(4,
                java.util.stream.StreamSupport.stream(toolResults.spliterator(), false)
                        .filter(message -> "tool".equals(message.path("role").asText()))
                        .filter(message -> message.path("tool_call_id").asText().startsWith("live-")).count());
    }

    private void verifyContinuationAndIsolation(int port, String conversation, String otherConversation)
            throws Exception {
        JsonNode second = send(port, conversation, "FOLLOW_UP_ONLY 请继续说明安装注意事项");
        assertFalse(second.has("error"), second.toString());
        assertEquals(1, summaries.size(), "continuation must not reimport and recompact the fixture");
        assertTrue(tasks.get(2).path("messages").toString().contains("已完成工具核对"));
        JsonNode isolated = send(port, otherConversation, QUERY);
        assertFalse(isolated.has("error"), isolated.toString());
        assertEquals(2, summaries.size());
        assertFalse(tasks.get(3).path("messages").toString().contains("FOLLOW_UP_ONLY"));
    }

    private static void verifyLogs(ListAppender<ILoggingEvent> logs) {
        String text = logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                .collect(java.util.stream.Collectors.joining("\n"));
        for (String phase : List.of("phase=import", "phase=continue", "phase=start", "phase=partition", "phase=attempt",
                "phase=fallback", "outcome=DETERMINISTIC_COMPACTED", "before_tokens=", "after_tokens=",
                "historical_summary=true", "Tool phase=complete", "reason=MODEL_ERROR", "trigger_tokens=22001",
                "tail_messages=8")) {
            assertTrue(text.contains(phase), "missing observation: " + phase);
        }
        assertFalse(text.contains("FOLLOW_UP_ONLY"));
        assertFalse(text.contains("最初要求"));
        assertFalse(text.contains("test-only"));
    }

    private void verifyDiagnostics(boolean diagnostics) throws IOException {
        try (var paths = Files.list(temp)) {
            var directories = paths.filter(path -> path.getFileName().toString().startsWith("diagnostics-")).toList();
            assertEquals(diagnostics ? 1 : 0, directories.size(), "content capture is opt-in");
            if (diagnostics) {
                String captured = Files.readString(directories.get(0).resolve("task-1-request.json"));
                assertTrue(captured.contains("[Historical reference:"));
                assertFalse(captured.contains("test-only"));
                assertTrue(Files.exists(directories.get(0).resolve("summary-1-request.json")));
                assertFalse(Files.exists(directories.get(0).resolve("summary-1-response.json")),
                        "a failed model call must not produce a successful response capture");
                JsonNode taskResponse = JSON.readTree(directories.get(0).resolve("task-2-response.json").toFile());
                assertTrue(taskResponse.path("content").asText().contains("已完成工具核对"),
                        "successful output callbacks must capture the actual model reply");
            }
        }
    }

    private void verifyStartup(org.springframework.context.ConfigurableApplicationContext app, int port)
            throws Exception {
        assertFalse(org.slf4j.LoggerFactory.getLogger("org.springframework.web").isDebugEnabled(),
                "default transport logs must not expose request bodies; root="
                        + app.getEnvironment().getProperty("logging.level.root") + "; web="
                        + app.getEnvironment().getProperty("logging.level.org.springframework.web"));
        var discovery = HttpClient.newHttpClient().send(HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:" + port + "/.well-known/agent-card.json")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, discovery.statusCode());
        assertFalse(JSON.readTree(discovery.body()).path("capabilities").path("streaming").asBoolean());
        assertTrue(tasks.isEmpty(), "startup must wait for manual requests");
        assertTrue(summaries.isEmpty());
    }

    private static JsonNode send(int port, String context, String text) throws Exception {
        var body = Map.of("jsonrpc", "2.0", "id", 1, "method", "SendMessage", "params", Map.of("message",
                Map.of("role", "ROLE_USER", "parts", List.of(Map.of("text", text)), "contextId", context)));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/a2a/"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    private void respond(HttpExchange exchange) throws IOException {
        JsonNode request = JSON.readTree(exchange.getRequestBody());
        boolean task = request.path("tools").isArray() && !request.path("tools").isEmpty();
        Object response;
        if (!task) {
            summaries.add(request);
            response = Map.of("error", Map.of("message", "scripted summary failure", "type", "test_error"));
        } else {
            tasks.add(request);
            String messages = request.path("messages").toString();
            boolean hasLiveResults = messages.contains("live-A");
            if (!hasLiveResults) {
                List<Object> calls = new ArrayList<>();
                for (String id : List.of("A", "B", "C", "D")) {
                    calls.add(Map.of("id", "live-" + id, "type", "function", "function",
                            Map.of("name", "get_product_details", "arguments",
                                    "{\"product_id\":\"" + id + "\",\"section\":\"basic\"}")));
                }
                response = completion(Map.of("role", "assistant", "content", "", "tool_calls", calls), "tool_calls");
            } else {
                response = completion(Map.of("role", "assistant", "content", "测试服务已完成工具核对。"), "stop");
            }
        }
        byte[] bytes = JSON.writeValueAsBytes(response);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(task ? 200 : 500, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static Object completion(Object message, String finish) {
        return Map.of("id", "test-response", "object", "chat.completion", "model", "test-model", "choices",
                List.of(Map.of("index", 0, "message", message, "finish_reason", finish)), "usage",
                Map.of("prompt_tokens", 1, "completion_tokens", 1, "total_tokens", 2));
    }
}

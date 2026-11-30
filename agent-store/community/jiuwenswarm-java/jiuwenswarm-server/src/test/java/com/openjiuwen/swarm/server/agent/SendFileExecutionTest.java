/* Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved. */
package com.openjiuwen.swarm.server.agent;

import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.swarm.agents.tools.SwarmToolRuntimeBindings;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.session.FileSessionStore;
import com.openjiuwen.swarm.common.session.HistoryRecord;
import com.openjiuwen.swarm.common.session.SessionCreateRequest;
import com.openjiuwen.swarm.server.e2a.QueryChunkEventMapper;
import com.openjiuwen.swarm.server.runtime.agent.HistoryAwareCoreAgentHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class SendFileExecutionTest {
    @TempDir Path temporary;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(40)
    void actualCoreToolLoopEmitsOneFileAndPreservesDownloadInHistory(boolean code) throws Exception {
        Path project = Files.createDirectory(temporary.resolve("project"));
        Path html = Files.writeString(project.resolve("game.html"), "<html>delivered</html>");
        List<Map<String, Object>> requests = new CopyOnWriteArrayList<>();
        HttpServer model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/v1/chat/completions", exchange -> {
            Map<String, Object> request = Json.MAPPER.readValue(exchange.getRequestBody(), Json.MAP_TYPE);
            requests.add(request);
            boolean first = requests.size() == 1;
            Map<String, Object> delta = first ? Map.of("role", "assistant", "content", "",
                    "tool_calls", List.of(Map.of("index", 0, "id", "deliver-call", "type", "function",
                            "function", Map.of("name", "send_file_to_user", "arguments", Json.stringify(
                                    Map.of("abs_file_path_list", html.toString()))))))
                    : Map.of("role", "assistant", "content", "File attached.");
            String reason = first ? "tool_calls" : "stop";
            boolean stream = Boolean.TRUE.equals(request.get("stream"));
            String body = stream
                    ? "data: " + Json.stringify(Map.of("choices", List.of(Map.of("index", 0, "delta", delta))))
                            + "\n\ndata: " + Json.stringify(Map.of("choices", List.of(
                                    Map.of("index", 0, "delta", Map.of(), "finish_reason", reason))))
                            + "\n\ndata: [DONE]\n\n"
                    : Json.stringify(Map.of("choices", List.of(Map.of(
                            "index", 0, "message", delta, "finish_reason", reason))));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        model.start();
        ResolvedLlmConfig config = ResolvedLlmConfig.builder().provider("openai").apiKey("local-test")
                .apiBase("http://127.0.0.1:" + model.getAddress().getPort() + "/v1").modelName("fake")
                .sslVerify(false).timeout(Duration.ofSeconds(5)).maxIterations(3).contextWindowLimit(4096).build();
        FileSessionStore store = new FileSessionStore(temporary.resolve("sessions"));
        String session = store.create(new SessionCreateRequest("delivery-test", "web", "", "", "agent",
                code ? "code" : "work", "", "project", project.toString())).metadata().sessionId();
        QueryChunkEventMapper mapper = new QueryChunkEventMapper(4096, "fake", session);
        List<Map<String, Object>> events = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> completed = new CompletableFuture<>();
        try (CodeAgentComponents components = new CodeAgentComponents(project, SwarmToolRuntimeBindings.none())) {
            DeepAgent agent = code
                    ? SwarmAgentFactory.buildCode("file-code", config, components.rails(),
                            List.of(), components.tools(), components.subagents(), project)
                    : SwarmAgentFactory.build("file-agent", "file", "test", config, List.of(), List.of(),
                            true, SwarmToolRuntimeBindings.none(), project);
            HistoryAwareCoreAgentHandler handler = new HistoryAwareCoreAgentHandler(agent);
            try {
                handler.start();
                ServeRequest serve = new ServeRequest();
                serve.setConversationId(session);
                serve.setMessages(List.of(Map.of("role", "user", "content", "Deliver game.html")));
                handler.streamQuery(serve, new QueryStreamObserver() {
                    @Override public void onNext(QueryChunk chunk) {
                        events.addAll(mapper.visibleEvents(chunk));
                    }
                    @Override public void onError(Throwable error) {
                        completed.completeExceptionally(error);
                    }
                    @Override public void onComplete() {
                        completed.complete(null);
                    }
                });
                completed.get(20, TimeUnit.SECONDS);
                assertThat(requests).hasSize(2);
                assertThat(String.valueOf(requests.getFirst().get("tools"))).contains("send_file_to_user");
                List<?> messages = (List<?>) requests.getLast().get("messages");
                assertThat(messages.stream().filter(item -> "tool".equals(((Map<?, ?>) item).get("role"))).toList())
                        .singleElement().satisfies(item -> {
                            Map<?, ?> message = (Map<?, ?>) item;
                            assertThat(message.get("tool_call_id")).isEqualTo("deliver-call");
                            assertThat(String.valueOf(message.get("content"))).contains("prepared", "game.html");
                        });
                assertThat(events.stream().filter(event -> "chat.file".equals(event.get("event_type"))).toList())
                        .singleElement().satisfies(event -> assertThat(event).containsEntry("tool_call_id", "deliver-call"));
                int ordinal = 0;
                for (Map<String, Object> event : mapper.toolEvents()) {
                    store.appendHistory(session, HistoryRecord.toolEvent("delivery", "web", event, ordinal++));
                }
                var restored = new FileSessionStore(temporary.resolve("sessions")).listHistory(session);
                assertThat(restored.stream().filter(record -> "chat.file".equals(record.eventType())).toList())
                        .singleElement().satisfies(record -> assertThat(Json.stringify(record.toMap()))
                                .contains("/file-api/download?session_id=" + session, "game.html"));
            } finally {
                handler.clearSession(session);
                handler.stop();
            }
        } finally {
            model.stop(0);
        }
    }
}

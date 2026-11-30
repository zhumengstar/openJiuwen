/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.tests;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.swarm.common.Json;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** Real-model smoke test for the WebUI text streaming contract. */
@Tag("system-test")
class WebUiRealModelSystemIT {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    @Test
    void streamsRealModelReplyBeforeFinalAndPersistsHistory() throws Exception {
        Assumptions.assumeTrue(configured("LLM_API_KEY") && configured("LLM_MODEL_NAME"),
                "LLM_API_KEY and LLM_MODEL_NAME are required for the real-model system test");
        URI gatewayUri = URI.create(environment("JIUWENSWARM_SYSTEM_GATEWAY_URL",
                "ws://127.0.0.1:18999/ws"));
        Duration responseTimeout = Duration.ofSeconds(integerEnvironment(
                "JIUWENSWARM_SYSTEM_MODEL_TIMEOUT_SECONDS", 120));
        boolean expectReasoning = booleanEnvironment("JIUWENSWARM_EXPECT_REASONING",
                environment("LLM_MODEL_NAME", "").startsWith("MiniMax-M"));
        String suffix = UUID.randomUUID().toString();
        String createId = "system-create-" + suffix;
        String chatId = "system-chat-" + suffix;
        String historyId = "system-history-" + suffix;

        try (BrowserSocket browser = BrowserSocket.connect(gatewayUri)) {
            browser.send(request(createId, "session.create", Map.of(
                    "create_token", "system-token-" + suffix,
                    "mode", "agent",
                    "work_mode", "work",
                    "title", "real-model-system-test")));
            Map<String, Object> created = browser.await(response(createId), responseTimeout);
            assertThat(created.get("ok")).isNotEqualTo(false);
            String sessionId = string(payload(created).get("session_id"));
            assertThat(sessionId).startsWith("session-");

            long chatStarted = System.nanoTime();
            browser.send(request(chatId, "chat.send", Map.of(
                    "session_id", sessionId,
                    "mode", "agent",
                    "work_mode", "work",
                    "content", "请用一句简短的中文问候回复。")));
            Map<String, Object> accepted = browser.await(response(chatId), responseTimeout);
            assertThat(payload(accepted)).containsEntry("accepted", true)
                    .containsEntry("session_id", sessionId);

            Map<String, Object> reasoning = expectReasoning
                    ? browser.await(event(chatId, "chat.reasoning"), responseTimeout)
                    : Map.of();
            Map<String, Object> firstDelta = browser.await(event(chatId, "chat.delta"), responseTimeout);
            long firstDeltaAt = System.nanoTime();
            Map<String, Object> terminal = browser.await(event(chatId, "chat.final"), responseTimeout);
            long finalAt = System.nanoTime();
            String finalText = string(payload(terminal).get("content"));

            assertThat(string(payload(firstDelta).get("content"))).isNotEmpty();
            if (expectReasoning) {
                assertThat(string(payload(reasoning).get("content"))).isNotEmpty();
                assertThat(string(payload(reasoning).get("timestamp"))).isNotEmpty();
                assertThat(string(payload(terminal).get("reasoning_content"))).isNotEmpty();
                assertThat(browser.received().indexOf(reasoning))
                        .isLessThan(browser.received().indexOf(firstDelta));
            }
            assertThat(firstDeltaAt).isGreaterThan(chatStarted).isLessThan(finalAt);
            assertThat(finalText).isNotEmpty();
            assertThat(payload(terminal)).containsEntry("is_complete", true)
                    .containsEntry("stream_id", chatId);

            browser.send(request(historyId, "history.get", Map.of(
                    "session_id", sessionId, "page_idx", 1)));
            Map<String, Object> userHistory = browser.await(history(sessionId, "user"), responseTimeout);
            Map<String, Object> assistantHistory = browser.await(history(sessionId, "assistant"), responseTimeout);
            browser.await(historyDone(sessionId), responseTimeout);

            assertThat(string(historyRecord(userHistory).get("content"))).isNotEmpty();
            assertThat(historyRecord(assistantHistory)).containsEntry("content", finalText);
            if (expectReasoning) {
                assertThat(string(historyRecord(assistantHistory).get("reasoning_content"))).isNotEmpty();
                assertThat(string(historyRecord(assistantHistory).get("reasoning_updated_at"))).isNotEmpty();
            }
            assertThat(browser.received()).filteredOn(event(chatId, "chat.final")).hasSize(1);
        }
    }

    private static Predicate<Map<String, Object>> response(String id) {
        return frame -> "res".equals(frame.get("type")) && id.equals(frame.get("id"));
    }

    private static Predicate<Map<String, Object>> event(String requestId, String eventName) {
        return frame -> "event".equals(frame.get("type"))
                && eventName.equals(frame.get("event"))
                && requestId.equals(string(payload(frame).get("request_id")));
    }

    private static Predicate<Map<String, Object>> history(String sessionId, String role) {
        return frame -> "history.message".equals(frame.get("event"))
                && sessionId.equals(payload(frame).get("session_id"))
                && role.equals(historyRecord(frame).get("role"));
    }

    private static Predicate<Map<String, Object>> historyDone(String sessionId) {
        return frame -> "history.message".equals(frame.get("event"))
                && sessionId.equals(payload(frame).get("session_id"))
                && "done".equals(payload(frame).get("status"));
    }

    private static String request(String id, String method, Map<String, Object> params) {
        return Json.stringify(Map.of("type", "req", "id", id, "method", method, "params", params));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payload(Map<String, Object> frame) {
        Object value = frame.get("payload");
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> historyRecord(Map<String, Object> frame) {
        Map<String, Object> outer = payload(frame);
        Object value = outer.get("message");
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : outer;
    }

    private static boolean configured(String name) {
        String value = System.getenv(name);
        return value != null && !value.isBlank();
    }

    private static String environment(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static int integerEnvironment(String name, int fallback) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Math.max(1, Integer.parseInt(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static boolean booleanEnvironment(String name, boolean fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : Boolean.parseBoolean(value);
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static final class BrowserSocket implements WebSocket.Listener, AutoCloseable {
        private final LinkedBlockingQueue<Map<String, Object>> pending = new LinkedBlockingQueue<>();
        private final List<Map<String, Object>> received = new CopyOnWriteArrayList<>();
        private final StringBuilder fragments = new StringBuilder();
        private WebSocket socket;

        static BrowserSocket connect(URI uri) {
            BrowserSocket listener = new BrowserSocket();
            listener.socket = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build()
                    .newWebSocketBuilder().connectTimeout(CONNECT_TIMEOUT)
                    .buildAsync(uri, listener).join();
            return listener;
        }

        void send(String text) {
            socket.sendText(text, true).join();
        }

        Map<String, Object> await(Predicate<Map<String, Object>> predicate, Duration timeout)
                throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            List<Map<String, Object>> deferred = new ArrayList<>();
            while (true) {
                for (Map<String, Object> frame : new ArrayList<>(pending)) {
                    if (predicate.test(frame) && pending.remove(frame)) {
                        pending.addAll(deferred);
                        return frame;
                    }
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    pending.addAll(deferred);
                    throw new AssertionError("Timed out waiting for WebSocket frame; received events="
                            + eventSummary(received));
                }
                Map<String, Object> frame = pending.poll(remaining, TimeUnit.NANOSECONDS);
                if (frame == null) {
                    pending.addAll(deferred);
                    throw new AssertionError("Timed out waiting for WebSocket frame; received events="
                            + eventSummary(received));
                }
                if (predicate.test(frame)) {
                    pending.addAll(deferred);
                    return frame;
                }
                deferred.add(frame);
            }
        }

        List<Map<String, Object>> received() {
            return List.copyOf(received);
        }

        @Override
        public void close() {
            if (socket != null && !socket.isOutputClosed()) {
                try {
                    socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
                } catch (RuntimeException ignored) {
                    // The Gateway may already have closed an idle system-test connection.
                }
            }
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            fragments.append(data);
            if (last) {
                Map<String, Object> frame = Json.parseMap(fragments.toString());
                fragments.setLength(0);
                received.add(frame);
                pending.add(frame);
            }
            webSocket.request(1);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            webSocket.request(1);
            return CompletableFuture.completedFuture(null);
        }

        private static List<String> eventSummary(List<Map<String, Object>> frames) {
            return frames.stream().map(frame -> string(frame.getOrDefault("event", frame.get("type"))))
                    .toList();
        }
    }
}

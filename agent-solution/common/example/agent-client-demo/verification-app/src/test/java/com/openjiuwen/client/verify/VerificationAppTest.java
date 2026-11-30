/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.verify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.mockgateway.MockGatewayServer;
import com.openjiuwen.mockruntime.MockRuntimeServer;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 双端点验证入口的选择、批次互斥与 SSE 回放测试。
 *
 * @since 2026-07-27
 */
class VerificationAppTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Test
    void allOriginalScenariosUseRealHttpAndKeepJavaFailureSemantics() throws Exception {
        HttpServer runtime = new MockRuntimeServer(0).startServer();
        MockGatewayServer gateway = new MockGatewayServer(0);
        try (VerificationApp app = new VerificationApp("http://127.0.0.1:" + runtime.getAddress().getPort(),
                "http://127.0.0.1:" + gateway.start())) {
            List<Map<String, Object>> events = new ArrayList<>();
            assertEquals(33, app.catalog().size());
            assertEquals(0, app.execute(app.select("all", Set.of()), events::add),
                    () -> events.stream().filter(e -> Boolean.FALSE.equals(e.get("ok"))).toList().toString());
            assertEquals(33, events.stream().filter(e -> "SCENARIO_END".equals(e.get("kind"))).count());
            assertEquals(1, events.stream().filter(e -> "RUN_END".equals(e.get("kind"))).count());
            JsonNode unknown = JSON.valueToTree(events.stream()
                    .filter(e -> "DETAIL".equals(e.get("kind"))
                            && "runtime/runtime-create-unknown".equals(e.get("scenarioId")))
                    .findFirst()
                    .orElseThrow()
                    .get("run"));
            assertEquals("CREATE_FAILED_NO_TASK_ID", unknown.path("snapshot").path("errorCode").asText());
            assertTrue(events.stream().anyMatch(e -> "DETAIL".equals(e.get("kind"))
                    && "runtime/nested-5".equals(e.get("scenarioId"))));
        } finally {
            runtime.stop(0);
            gateway.stop();
        }
    }

    @Test
    void unavailableRuntimeRunsGatewayAndRejectsUnknownIds() throws Exception {
        MockGatewayServer gateway = new MockGatewayServer(0);
        try (VerificationApp app = new VerificationApp("http://127.0.0.1:0", "http://127.0.0.1:" + gateway.start())) {
            List<Map<String, Object>> events = new ArrayList<>();
            assertEquals(1, app.execute(app.select("all", Set.of("runtime/single", "gateway/s4")), events::add));
            assertTrue(events.stream().anyMatch(e -> "SCENARIO_END".equals(e.get("kind"))
                    && "gateway/s4".equals(e.get("scenarioId")) && Boolean.TRUE.equals(e.get("ok"))));
            assertEquals(false, events.get(events.size() - 1).get("ok"));
            assertThrows(IllegalArgumentException.class, () -> app.select("other", Set.of()));
            assertThrows(IllegalArgumentException.class, () -> app.select("all", Set.of("missing")));
            assertThrows(IllegalArgumentException.class, () -> app.select("gateway", Set.of("runtime/single")));
        } finally {
            gateway.stop();
        }
    }

    @Test
    void boardPreventsOverlappingBatchesAndDebugAndRestoresStateOverSse() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HttpServer delayed = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        delayed.createContext("/a2a", ex -> {
            entered.countDown();
            try {
                release.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException error) {
                ex.sendResponseHeaders(503, -1);
                ex.close();
                return;
            }
            ex.sendResponseHeaders(503, -1);
            ex.close();
        });
        delayed.start();
        try (VerificationUiServer board = new VerificationUiServer(0,
                new VerificationApp("http://127.0.0.1:0", "http://127.0.0.1:" + delayed.getAddress().getPort()))) {
            String base = "http://127.0.0.1:" + board.start();
            assertEquals(33, JSON.readTree(get(base + "/api/scenarios").body()).path("scenarios").size());
            assertEquals(400, post(base + "/api/run?ids=bad", "").statusCode());
            assertEquals(202, post(base + "/api/run?mode=gateway&ids=gateway%2Fs1", "").statusCode());
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertEquals(409, post(base + "/api/run", "").statusCode());
            assertEquals(409, post(base + "/api/runtime/run", "{\"scenario\":\"single\"}").statusCode());
            release.countDown();
            JsonNode state = waitUntilIdle(base);
            assertFalse(state.path("running").asBoolean());
            assertTrue(state.path("events").toString().contains("RUN_END"));
            var response = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/api/events"))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(),
                    java.nio.charset.StandardCharsets.UTF_8))) {
                assertEquals("event: state", reader.readLine());
                String data = reader.readLine();
                assertTrue(data.contains("gateway/s1"));
                assertTrue(data.contains("RUN_END"));
            }
        } finally {
            release.countDown();
            delayed.stop(0);
        }
    }

    private static JsonNode waitUntilIdle(String base) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        JsonNode state;
        do {
            state = JSON.readTree(get(base + "/api/status").body());
            if (!state.path("running").asBoolean()) {
                break;
            }
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        return state;
    }

    private static HttpResponse<String> get(String url) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(String url, String body) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
}

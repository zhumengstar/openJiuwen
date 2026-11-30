package com.openjiuwen.swarm.extensions.yuanrong;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("integration")
class YuanrongStreamingIT {
    @Test
    void streamsFirstSseChunkBeforeResponseCompletionAndClosesBody() throws Exception {
        CountDownLatch allowSecond = new CountDownLatch(1);
        CountDownLatch handlerFinished = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                output.write(("data: {\"request_id\":\"r\",\"channel_id\":\"web\","
                        + "\"payload\":{\"content\":\"first\"},\"is_complete\":false}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                output.flush();
                allowSecond.await();
                output.write(("data: {\"request_id\":\"r\",\"channel_id\":\"web\","
                        + "\"payload\":{\"content\":\"second\"},\"is_complete\":true}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            } finally {
                handlerFinished.countDown();
            }
        });
        server.start();
        var client = new YuanrongFrontendAgentClient("http://127.0.0.1:" + server.getAddress().getPort(),
                "urn:test", 1, 10, 20, "default", 900);
        try {
            client.connect("unused").join();
            E2AEnvelope envelope = new E2AEnvelope();
            envelope.setRequestId("r"); envelope.setChannel("web"); envelope.setSessionId("s");
            try (var stream = client.sendRequestStream(envelope)) {
                var iterator = stream.iterator();
                assertThat(iterator.next().getPayload()).containsEntry("content", "first");
                assertThat(allowSecond.getCount()).isOne();
                allowSecond.countDown();
                assertThat(iterator.next().getPayload()).containsEntry("content", "second");
            }
            assertThat(handlerFinished.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            allowSecond.countDown();
            client.close();
            server.stop(0);
        }
    }

    @Test
    void exercisesUnarySandboxAndFileApisOverLoopbackHttp() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> range = new AtomicReference<>();
        AtomicReference<String> uploadBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            if (path.contains("/serverless/v1/functions/")) {
                respond(exchange, 200, "application/json", "{\"request_id\":\"r\","
                        + "\"channel_id\":\"web\",\"ok\":true,"
                        + "\"payload\":{\"content\":\"done\"}}");
            } else if ("POST".equals(method) && "/api/agent".equals(path)) {
                respond(exchange, 200, "application/json", "{\"innerCode\":\"0\","
                        + "\"body\":\"{\\\"success\\\":true,\\\"instance_id\\\":\\\"instance-1\\\"}\"}");
            } else if ("DELETE".equals(method) && "/api/agent/instance-1".equals(path)) {
                respond(exchange, 200, "application/json", "{\"success\":true}");
            } else if ("GET".equals(method) && "/api/agent/instance-1".equals(path)) {
                respond(exchange, 200, "application/json",
                        "{\"success\":true,\"instance\":{\"status\":\"ready\"}}");
            } else if (path.endsWith("/files/upload")) {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                uploadBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                respond(exchange, 200, "application/json",
                        "{\"success\":true,\"path\":\"/home/agentos/report.txt\",\"size\":5}");
            } else if (path.endsWith("/files/download")) {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                range.set(exchange.getRequestHeaders().getFirst("Range"));
                exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                exchange.getResponseHeaders().set("Content-Range", "bytes 2-4/5");
                byte[] content = "llo".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(206, content.length);
                exchange.getResponseBody().write(content);
                exchange.close();
            } else if (path.endsWith("/files/list")) {
                respond(exchange, 200, "application/json",
                        "{\"success\":true,\"items\":[{\"path\":\"/home/agentos/report.txt\"}]}");
            } else {
                respond(exchange, 404, "application/json", "{\"error\":\"not found\"}");
            }
        });
        server.start();

        var client = new YuanrongFrontendAgentClient("http://127.0.0.1:" + server.getAddress().getPort(),
                "urn:test", 2, 10, 20, "agents", 120);
        try {
            client.connect("unused").join();
            assertThat(client.isServerReady()).isTrue();
            assertThat(client.getFunctionVersionUrn()).isEqualTo("urn:test");
            assertThat(client.getAgentNamespace()).isEqualTo("agents");

            E2AEnvelope envelope = new E2AEnvelope();
            envelope.setRequestId("r"); envelope.setChannel("web"); envelope.setSessionId("session-1");
            envelope.setUserId("alice");
            assertThat(client.sendRequest(envelope).join().getPayload()).containsEntry("content", "done");

            Map<String, Object> runtime = Map.of("runtime", "python3.11", "sandbox_type", "docker",
                    "rootfs", Map.of("imageurl", "registry/image:1", "user", "agentos",
                            "ports", List.of("tcp:22")),
                    "cpu", 1000, "memory", 2048, "cmds", List.of(List.of("run")));
            SandboxInfo sandbox = client.createSandbox("ns", "agent", "/workspace", runtime,
                    Map.of("A", "B"), List.of(Map.of("source", "/tmp", "target", "/tmp"))).join();
            assertThat(sandbox.sandboxId()).isEqualTo("instance-1");
            assertThat(client.getAgentInfo("instance-1").join()).containsEntry("status", "ready");

            assertThat(client.uploadAgentFile("instance-1", "/home/agentos/report.txt",
                    "hello".getBytes(StandardCharsets.UTF_8), Map.of("Authorization", "Bearer token")).join())
                    .containsEntry("size", 5L);
            assertThat(uploadBody.get()).contains("report.txt").contains("hello");
            AgentFileDownloadChunk chunk = client.downloadAgentFile("instance-1", "/home/agentos/report.txt",
                    2, 3, Map.of("Authorization", "Bearer token")).join();
            assertThat(new String(chunk.data(), StandardCharsets.UTF_8)).isEqualTo("llo");
            assertThat(chunk.size()).isEqualTo(5);
            assertThat(chunk.eof()).isTrue();
            assertThat(authorization).hasValue("Bearer token");
            assertThat(range).hasValue("bytes=2-4");
            assertThat(client.listAgentFiles("instance-1", "/home/agentos", true, 2, Map.of()).join())
                    .singleElement().satisfies(item -> assertThat(item)
                            .containsEntry("path", "/home/agentos/report.txt"));
            client.deleteSandbox("instance-1").join();
            client.disconnect().join();
            assertThat(client.isServerReady()).isFalse();
        } finally {
            client.close();
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, int status, String contentType, String body)
            throws IOException {
        byte[] content = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, content.length);
        try (var output = exchange.getResponseBody()) {
            output.write(content);
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.nodes.FlowPluginNode;
import com.openjiuwen.studio.dsl.util.OutboundUrlSafety;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * SSE line protocol + live HTTP SSE for FlowApi IR stream path.
 *
 * @since 2026-08-26
 */

class RestfulApiSseClientTest {
    @Test
    void parseSseDataLines_stripsPrefixLikePython() {
        String body = "event: msg\ndata:{\"a\":1}\n\ndata: chunk-2\n:comment\ndata:last\n";
        assertThat(RestfulApiSseClient.parseSseDataLines(body))
                .containsExactly("{\"a\":1}", " chunk-2", "last");
    }

    @Test
    void parseSseDataLines_ignoresNonData() {
        assertThat(RestfulApiSseClient.parseSseDataLines("hello\nid: 1\n")).isEmpty();
    }

    @Test
    void parseSseDataLines_rejectsOversizedLine() {
        String huge = "data:" + "x".repeat(OutboundUrlSafety.MAX_SSE_LINE_CHARS + 8) + "\n";
        assertThatThrownBy(() -> RestfulApiSseClient.parseSseDataLines(huge))
                .isInstanceOf(java.io.UncheckedIOException.class)
                .hasMessageContaining("SSE line exceeds");
    }
    @Test
    void liveHttpSse_streamYieldsDataLinesThenFinish() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/sse", exchange -> {
            byte[] bytes = "data:hello\ndata:world\n".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.setExecutor(new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()));
        server.start();
        try {
            int port = server.getAddress().getPort();
            String url = "http://127.0.0.1:" + port + "/sse";
            ComponentExecutable exec = FlowPluginNode.fromConfigs("api_sse", Map.of(
                                    "url",
                                    url,
                                    "method",
                                    "GET",
                                    "userFields",
                                    Map.of("outputs", List.of(Map.of("id", "out", "required", true)))),
                                            NodeBuildContext.defaults("wf").toolRegistry());
            Iterator<Object> it =
                    exec.stream(Map.of("userFields", Map.of()), Mockito.mock(NodeSessionApi.class), null);
            List<Object> frames = new ArrayList<>();
            it.forEachRemaining(frames::add);
            // 2 SSE chunks + finish
            assertThat(frames.size()).isGreaterThanOrEqualTo(3);
            @SuppressWarnings("unchecked")
            Map<String, Object> first = (Map<String, Object>) frames.get(0);
            @SuppressWarnings("unchecked")
            Map<String, Object> meta0 = (Map<String, Object>) first.get("__stream_metadata__");
            assertThat(meta0).containsEntry("messages_type", "streaming");
            @SuppressWarnings("unchecked")
            Map<String, Object> last = (Map<String, Object>) frames.get(frames.size() - 1);
            @SuppressWarnings("unchecked")
            Map<String, Object> metaLast = (Map<String, Object>) last.get("__stream_metadata__");
            assertThat(metaLast).containsEntry("messages_type", "finish");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void liveHttpSse_non2xxThrows() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/bad", exchange -> {
            byte[] body = "{\"error\":\"upstream boom\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.setExecutor(new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()));
        server.start();
        try {
            int port = server.getAddress().getPort();
            FlowApiEngine engine = new FlowApiEngine("n");
            engine.init(Map.of("url", "http://127.0.0.1:" + port + "/bad?token=hide", "method", "GET"));
            assertThatThrownBy(
                    () -> engine.stream(
                            Map.of("userFields", Map.of()),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .hasMessageContaining("101745")
                    .hasMessageContaining("HTTP 500")
                    .hasMessageContaining("path=/bad")
                    .hasMessageContaining("upstream boom")
                    .hasMessageNotContaining("token=hide");
        } finally {
            server.stop(0);
        }
    }

    // Oracle HTTP_METHOD whitelist also contains CONNECT; Java HttpClient rejects it
    // ("method CONNECT is not supported"), so CONNECT is exercised via unsupportedMethodThrows.
    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD", "POST", "PUT", "DELETE", "OPTIONS", "TRACE", "PATCH"})
    void liveHttpSse_oracleMethodWhitelistReachesServer(String method) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String[] received = new String[1];
        server.createContext("/m", exchange -> {
            received[0] = exchange.getRequestMethod();
            byte[] bytes = "data:ok\n".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, -1);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.setExecutor(new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()));
        server.start();
        try {
            int port = server.getAddress().getPort();
            ComponentExecutable exec = FlowPluginNode.fromConfigs("api_sse", Map.of(
                                    "url",
                                    "http://127.0.0.1:" + port + "/m",
                                    "method",
                                    method,
                                    "userFields",
                                    Map.of("outputs", List.of(Map.of("id", "out", "required", true)))),
                                            NodeBuildContext.defaults("wf").toolRegistry());
            Iterator<Object> it =
                    exec.stream(Map.of("userFields", Map.of()), Mockito.mock(NodeSessionApi.class), null);
            List<Object> frames = new ArrayList<>();
            it.forEachRemaining(frames::add);
            assertThat(received[0]).isEqualTo(method);
            assertThat(frames).isNotEmpty();
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"head", "patch", "get"})
    void liveHttpSse_lowerCaseMethodIsNormalizedToToken(String method) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String[] received = new String[1];
        server.createContext("/m", exchange -> {
            received[0] = exchange.getRequestMethod();
            byte[] bytes = "data:ok\n".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, -1);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.setExecutor(new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()));
        server.start();
        try {
            int port = server.getAddress().getPort();
            ComponentExecutable exec = FlowPluginNode.fromConfigs("api_sse", Map.of(
                                    "url",
                                    "http://127.0.0.1:" + port + "/m",
                                    "method",
                                    method,
                                    "userFields",
                                    Map.of("outputs", List.of(Map.of("id", "out", "required", true)))),
                                            NodeBuildContext.defaults("wf").toolRegistry());
            Iterator<Object> it =
                    exec.stream(Map.of("userFields", Map.of()), Mockito.mock(NodeSessionApi.class), null);
            List<Object> frames = new ArrayList<>();
            it.forEachRemaining(frames::add);
            assertThat(received[0]).isEqualTo(method.toUpperCase(java.util.Locale.ROOT));
            assertThat(frames).isNotEmpty();
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"BREW", "CONNECT"})
    void liveHttpSse_unsupportedMethodThrows(String method) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/m", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().close();
        });
        server.setExecutor(new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()));
        server.start();
        try {
            int port = server.getAddress().getPort();
            // FlowApiEngine path
            FlowApiEngine engine = new FlowApiEngine("n");
            engine.init(Map.of("url", "http://127.0.0.1:" + port + "/m", "method", method));
            assertThatThrownBy(
                    () -> engine.stream(
                            Map.of("userFields", Map.of()),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(com.openjiuwen.studio.dsl.exec.NodeExecutionException.class)
                    .hasMessageContaining("101745");
            // RestfulApiSseClient path (SSE plugin node)
            ComponentExecutable exec = FlowPluginNode.fromConfigs("api_sse", Map.of(
                                    "url",
                                    "http://127.0.0.1:" + port + "/m",
                                    "method",
                                    method,
                                    "userFields",
                                    Map.of("outputs", List.of(Map.of("id", "out", "required", true)))),
                                            NodeBuildContext.defaults("wf").toolRegistry());
            assertThatThrownBy(() -> {
                Iterator<Object> it =
                        exec.stream(Map.of("userFields", Map.of()), Mockito.mock(NodeSessionApi.class), null);
                List<Object> frames = new ArrayList<>();
                it.forEachRemaining(frames::add);
            }).isInstanceOf(com.openjiuwen.studio.dsl.exec.NodeExecutionException.class)
                    .hasMessageContaining("101745");
        } finally {
            server.stop(0);
        }
    }
}

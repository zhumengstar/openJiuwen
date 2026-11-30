/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.parity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 确定性 mock LLM 服务（OpenAI 兼容）——parity harness 的执行面。
 *
 * <p>方法论参照 claw-code mock-anthropic-service：协议忠实的确定性 mock +
 * 脚本化回合 + <b>请求转录</b>（golden 判据的数据源——断言落在协议层，
 * 不碰被测内部状态）。按请求的 {@code stream} 开关回 JSON 或 SSE chunk 流。</p>
 *
 * <p>脚本耗尽即 500 fail-loud（场景写错立刻炸，不静默兜底）。</p>
 *
 * @since 0.1.3
 */
public final class MockLlmServer implements AutoCloseable {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpServer server;

    private final List<String> requestLog = Collections.synchronizedList(new ArrayList<>());

    private final List<String> requestPaths = Collections.synchronizedList(new ArrayList<>());

    private final ConcurrentLinkedDeque<Turn> script = new ConcurrentLinkedDeque<>();

    private final AtomicInteger completionSeq = new AtomicInteger();

    private MockLlmServer(HttpServer server) {
        this.server = server;
    }

    /** 一个脚本回合：文本回答，或一次工具调用（toolName 非空时）。 */
    public record Turn(String content, String toolName, String toolArguments) {
        /** 纯文本回合。
         *
         * @param content 回答文本
         * @return 回合
         */
        public static Turn text(String content) {
            return new Turn(content, null, null);
        }

        /** 工具调用回合。
         *
         * @param name 工具名
         * @param argumentsJson 参数 JSON 文本
         * @return 回合
         */
        public static Turn toolCall(String name, String argumentsJson) {
            return new Turn(null, name, argumentsJson);
        }
    }

    /**
     * 启动 mock（随机端口）并装载脚本。
     *
     * @param turns 脚本回合（按消费顺序）
     * @return 已启动的 mock
     */
    public static MockLlmServer start(final Turn... turns) {
        try {
            HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            MockLlmServer mock = new MockLlmServer(httpServer);
            for (Turn turn : turns) {
                mock.script.add(turn);
            }
            httpServer.createContext("/", mock::handle);
            httpServer.start();
            return mock;
        } catch (IOException ex) {
            throw new IllegalStateException("mock llm server failed to start: " + ex.getMessage(), ex);
        }
    }

    /**
     * 获取 base URL。
     *
     * @return base URL（含 host:port，作为 backend.base_url 注入）
     */
    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /**
     * 获取请求体转录。
     *
     * @return 请求体转录（golden 数据源；顺序即调用序）
     */
    public List<String> requestLog() {
        return List.copyOf(requestLog);
    }

    /**
     * 取请求路径转录。
     *
     * @return 请求路径转录（协议核对用）
     */
    public List<String> requestPaths() {
        return List.copyOf(requestPaths);
    }

    private void handle(final HttpExchange exchange) throws IOException {
        try {
            if (!"POST".equals(exchange.getRequestMethod())
                    || !exchange.getRequestURI().getPath().endsWith("chat/completions")) {
                respond(exchange, 404, "{\"error\":\"mock only serves POST *chat/completions\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requestLog.add(body);
            requestPaths.add(exchange.getRequestURI().getPath());
            Turn turn = script.poll();
            if (turn == null) {
                respond(exchange, 500, "{\"error\":\"mock script exhausted — scenario wrote too few turns\"}");
                return;
            }
            boolean stream = body.contains("\"stream\":true") || body.contains("\"stream\": true");
            if (stream) {
                byte[] sse = sseBody(turn).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, sse.length);
                exchange.getResponseBody().write(sse);
            } else {
                respond(exchange, 200, jsonBody(turn));
            }
        } finally {
            exchange.close();
        }
    }

    private static void respond(final HttpExchange exchange, final int status, final String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private String jsonBody(final Turn turn) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("id", "chatcmpl-mock-" + completionSeq.incrementAndGet());
        root.put("object", "chat.completion");
        root.put("created", 1_700_000_000L);
        root.put("model", "mock-model");
        ArrayNode choices = root.putArray("choices");
        ObjectNode choice = choices.addObject();
        choice.put("index", 0);
        ObjectNode message = choice.putObject("message");
        message.put("role", "assistant");
        if (turn.toolName() != null) {
            message.putNull("content");
            ArrayNode toolCalls = message.putArray("tool_calls");
            ObjectNode call = toolCalls.addObject();
            call.put("id", "call-mock-" + completionSeq.get());
            call.put("type", "function");
            ObjectNode function = call.putObject("function");
            function.put("name", turn.toolName());
            function.put("arguments", turn.toolArguments() == null ? "{}" : turn.toolArguments());
            choice.put("finish_reason", "tool_calls");
        } else {
            message.put("content", turn.content() == null ? "" : turn.content());
            choice.put("finish_reason", "stop");
        }
        ObjectNode usage = root.putObject("usage");
        usage.put("prompt_tokens", 1);
        usage.put("completion_tokens", 1);
        usage.put("total_tokens", 2);
        return root.toString();
    }

    private String sseBody(final Turn turn) {
        StringBuilder sse = new StringBuilder();
        String id = "chatcmpl-mock-" + completionSeq.incrementAndGet();
        ObjectNode roleDelta = MAPPER.createObjectNode();
        roleDelta.put("role", "assistant");
        sse.append(chunk(id, roleDelta, null)).append("\n\n");
        if (turn.toolName() != null) {
            ObjectNode function = MAPPER.createObjectNode();
            function.put("name", turn.toolName());
            function.put("arguments", turn.toolArguments() == null ? "{}" : turn.toolArguments());
            ObjectNode toolCall = MAPPER.createObjectNode();
            toolCall.put("index", 0);
            toolCall.put("id", "call-mock-" + completionSeq.get());
            toolCall.put("type", "function");
            toolCall.set("function", function);
            ObjectNode delta = MAPPER.createObjectNode();
            delta.set("tool_calls", MAPPER.createArrayNode().add(toolCall));
            sse.append(chunk(id, delta, null)).append("\n\n");
            sse.append(chunk(id, MAPPER.createObjectNode(), "tool_calls")).append("\n\n");
        } else {
            ObjectNode delta = MAPPER.createObjectNode();
            delta.put("content", turn.content() == null ? "" : turn.content());
            sse.append(chunk(id, delta, null)).append("\n\n");
            sse.append(chunk(id, MAPPER.createObjectNode(), "stop")).append("\n\n");
        }
        sse.append("data: [DONE]\n\n");
        return sse.toString();
    }

    private static String chunk(final String id, final ObjectNode delta, final String finishReason) {
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("id", id);
        frame.put("object", "chat.completion.chunk");
        ArrayNode choices = frame.putArray("choices");
        ObjectNode choice = choices.addObject();
        choice.put("index", 0);
        choice.set("delta", delta);
        if (finishReason == null) {
            choice.putNull("finish_reason");
        } else {
            choice.put("finish_reason", finishReason);
        }
        return "data: " + frame;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}

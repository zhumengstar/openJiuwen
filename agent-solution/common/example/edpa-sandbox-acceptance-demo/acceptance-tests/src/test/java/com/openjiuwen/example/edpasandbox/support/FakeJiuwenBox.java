/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.edpasandbox.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 内存版 jiuwenbox REST 桩（对齐 {@code JiuwenBoxClient} 的端点契约）：
 * {@code POST /api/v1/sandboxes}、{@code DELETE /api/v1/sandboxes/{id}}、
 * {@code POST /api/v1/sandboxes/{id}/exec}、{@code POST /api/v1/sandboxes/{id}/upload}。
 *
 * <p>对 FEAT-049 黑盒验收提供三类故障注入：实例丢失（404）、服务重启（清空实例）、
 * exec 失败（非零 exitCode），并记录 upload 调用次数（供 R1 幂等断言）。</p>
 *
 * @since 0.1.2
 */
public final class FakeJiuwenBox implements AutoCloseable {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpServer server;
    private final int port;

    /** 沙箱实例注册表：sandboxId -> 是否存活。 */
    private final Map<String, Boolean> sandboxes = new ConcurrentHashMap<>();
    private final AtomicInteger idCounter = new AtomicInteger();
    private final AtomicInteger uploadCount = new AtomicInteger();
    private final AtomicInteger execCount = new AtomicInteger();

    /** 为 true 时，下一次 exec 返回 exit_code=1（脚本执行失败注入）。 */
    private volatile boolean failNextExec;

    public FakeJiuwenBox(int port) {
        this.port = port;
        try {
            this.server = HttpServer.create(new InetSocketAddress(port), 0);
        } catch (IOException e) {
            throw new IllegalStateException("failed to bind FakeJiuwenBox on port " + port, e);
        }
        server.createContext("/api/v1/sandboxes", this::handleSandboxes);
        server.createContext("/api/v1/timeout", this::handleTimeout);
    }

    /**
     * 启动桩，返回可用 base URL（无尾斜杠）。
     *
     * @return 可用的 base URL
     */
    public String start() {
        server.start();
        return "http://127.0.0.1:" + port;
    }

    /**
     * 模拟实例丢失：从注册表移除指定沙箱，后续 exec/upload 对其返回 404 "sandbox ... not found"。
     *
     * @param sandboxId 待移除的沙箱 ID
     */
    public void dropSandbox(String sandboxId) {
        sandboxes.remove(sandboxId);
    }

    /**
     * 模拟 jiuwenbox 服务重启：清空全部实例（实例全丢）。
     */
    public void restart() {
        sandboxes.clear();
    }

    /**
     * 注入一次 exec 失败（下一次 exec 返回 exit_code=1）。
     */
    public void failNextExec() {
        this.failNextExec = true;
    }

    /**
     * upload（deployTo）调用次数，供 R1 幂等断言。
     *
     * @return 累计 upload 次数
     */
    public int uploadCount() {
        return uploadCount.get();
    }

    /**
     * exec 调用次数。
     *
     * @return 累计 exec 次数
     */
    public int execCount() {
        return execCount.get();
    }

    /**
     * 指定沙箱是否仍在注册表中。
     *
     * @param sandboxId 沙箱 ID
     * @return 存在返回 true
     */
    public boolean knowsSandbox(String sandboxId) {
        return sandboxes.containsKey(sandboxId);
    }

    private void handleSandboxes(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        // 集合端点：POST /api/v1/sandboxes
        if ("/api/v1/sandboxes".equals(path)) {
            if ("POST".equals(method)) {
                String id = "edp-" + idCounter.incrementAndGet();
                sandboxes.put(id, true);
                respond(exchange, 200, "{\"id\":\"" + id + "\"}");
                return;
            }
            respond(exchange, 405, "{\"error\":\"method not allowed\"}");
            return;
        }
        // 实例端点：/api/v1/sandboxes/{id}[/exec|/upload|/files|/download|/search]
        String[] segments = path.substring("/api/v1/sandboxes/".length()).split("/", 2);
        String sandboxId = segments[0];
        String sub = segments.length > 1 ? segments[1] : "";
        if (!sandboxes.containsKey(sandboxId)) {
            respond(exchange, 404, "{\"error\":\"sandbox " + sandboxId + " not found\"}");
            return;
        }
        switch (sub) {
        case "" -> {
            if ("DELETE".equals(method)) {
                sandboxes.remove(sandboxId);
                respond(exchange, 200, "{}");
            } else {
                respond(exchange, 405, "{\"error\":\"method not allowed\"}");
            }
        }
        case "exec" -> handleExec(exchange);
        case "upload" -> {
            uploadCount.incrementAndGet();
            respond(exchange, 200, "{}");
        }
        case "files" -> respond(exchange, 200, "{\"items\":[]}");
        case "download" -> respond(exchange, 200, "");
        default -> respond(exchange, 404, "{\"error\":\"unknown sub-path " + sub + "\"}");
        }
    }

    private void handleExec(HttpExchange exchange) throws IOException {
        execCount.incrementAndGet();
        JsonNode body = MAPPER.readTree(exchange.getRequestBody());
        JsonNode command = body.path("command");
        List<String> joined = new ArrayList<>();
        if (command.isArray()) {
            command.forEach(n -> joined.add(n.asText()));
        }
        String cmd = String.join(" ", joined);
        int exitCode;
        String stdout;
        String stderr;
        if (failNextExec) {
            failNextExec = false;
            exitCode = 1;
            stdout = "";
            stderr = "injected command failure";
        } else if (cmd.contains("echo")) {
            exitCode = 0;
            stdout = cmd.contains("sandbox-ok") ? "sandbox-ok\n" : "ok\n";
            stderr = "";
        } else {
            exitCode = 0;
            stdout = "fake-exec-ok\n";
            stderr = "";
        }
        respond(exchange, 200,
                "{\"stdout\":\"" + escape(stdout) + "\",\"stderr\":\"" + escape(stderr)
                        + "\",\"exit_code\":" + exitCode + "}");
    }

    private void handleTimeout(HttpExchange exchange) throws IOException {
        respond(exchange, 200, "{}");
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    private static void respond(HttpExchange exchange, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
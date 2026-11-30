/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * 一个 HTTP 服务承载双模式批次验证及 Runtime 详细调试。
 *
 * @since 2026-07-27
 */
public final class VerificationUiServer implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Logger LOG = VerificationApp.console(VerificationUiServer.class);

    private final int port;
    private final VerificationApp app;
    private final VerificationGate gate = new VerificationGate();
    private final ExecutorService workers = newUiWorkers();
    private final Object lock = new Object();
    private final List<Map<String, Object>> events = new ArrayList<>();
    private long runId;
    private boolean running;
    private volatile boolean closed;
    private HttpServer server;

    public VerificationUiServer(int port) {
        this(port, VerificationApp.configured());
    }

    public VerificationUiServer(int port, VerificationApp app) {
        this.port = port;
        this.app = app;
    }

    /**
     * 创建与 CachedThreadPool 等价的守护线程池。
     *
     * @return 界面请求与批次任务使用的线程池
     */
    private static ExecutorService newUiWorkers() {
        return new ThreadPoolExecutor(0, Integer.MAX_VALUE, 60L, TimeUnit.SECONDS,
                new SynchronousQueue<>(), runnable -> {
                    Thread thread = Executors.defaultThreadFactory().newThread(runnable);
                    thread.setName("verification-ui");
                    thread.setDaemon(true);
                    thread.setUncaughtExceptionHandler((worker, error) -> {
                        if (LOG.isLoggable(Level.WARNING)) {
                            LOG.log(Level.WARNING, "uncaught exception in " + worker.getName(), error);
                        }
                    });
                    return thread;
                });
    }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(System.getenv().getOrDefault("UI_PORT", "9090"));
        if (args.length > 0 && !args[0].startsWith("--")) {
            port = Integer.parseInt(args[0]);
        }
        try (VerificationUiServer ui = new VerificationUiServer(port)) {
            Thread hook = Executors.defaultThreadFactory().newThread(ui::close);
            hook.setName("verification-ui-shutdown");
            hook.setUncaughtExceptionHandler((thread, error) -> {
                if (LOG.isLoggable(Level.WARNING)) {
                    LOG.log(Level.WARNING, "uncaught exception in " + thread.getName(), error);
                }
            });
            Runtime.getRuntime().addShutdownHook(hook);
            int bound = ui.start();
            if (LOG.isLoggable(Level.INFO)) {
                String page = "Java SDK dual-mode verification: http://127.0.0.1:" + bound + "/";
                LOG.info(page);
            }
            Thread.currentThread().join();
        }
    }

    /**
     * 绑定本机回环地址并启动验证页。
     *
     * @return 实际监听端口
     * @throws IOException 端口绑定失败
     */
    public int start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.setExecutor(workers);
        server.createContext("/", this::handle);
        app.runtime.register(server, gate);
        server.start();
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod();
        if ("/api/run".equals(path) && "POST".equals(method)) {
            run(ex);
        } else if (!"GET".equals(method)) {
            json(ex, 405, Map.of("message", "method not allowed"));
        } else if ("/api/scenarios".equals(path)) {
            json(ex, 200, Map.of("targets", app.targets(), "scenarios", app.catalog()));
        } else if ("/api/status".equals(path)) {
            Map<String, Object> snapshot;
            synchronized (lock) {
                snapshot = state();
            }
            json(ex, 200, snapshot);
        } else if ("/api/events".equals(path)) {
            stream(ex);
        } else {
            String file = "/".equals(path) ? "/index.html" : path;
            if (!Set.of("/index.html", "/app.js", "/app.css", "/runtime-debug.js", "/runtime-debug.css")
                    .contains(file)) {
                json(ex, 404, Map.of("message", "not found"));
                return;
            }
            try (InputStream in = getClass().getResourceAsStream("/web" + file)) {
                if (in == null) {
                    json(ex, 404, Map.of("message", "not found"));
                    return;
                }
                String type = file.endsWith(".js") ? "text/javascript"
                        : file.endsWith(".css") ? "text/css" : "text/html";
                send(ex, 200, type + "; charset=utf-8", in.readAllBytes());
            }
        }
    }

    private void run(HttpExchange ex) throws IOException {
        List<VerificationApp.Scenario> selected;
        try {
            Map<String, String> params = query(ex.getRequestURI().getRawQuery());
            Set<String> ids = Arrays.stream(params.getOrDefault("ids", "").split(","))
                    .filter(id -> !id.isBlank()).collect(Collectors.toSet());
            selected = app.select(params.getOrDefault("mode", "all"), ids);
        } catch (IllegalArgumentException error) {
            json(ex, 400, Map.of("message", error.getMessage()));
            return;
        }
        if (!gate.beginBatch()) {
            json(ex, 409, Map.of("message", "已有批次或 Runtime 调试正在运行"));
            return;
        }
        synchronized (lock) {
            running = true;
            runId++;
            events.clear();
        }
        workers.execute(() -> {
            try {
                app.execute(selected, this::publish);
            } catch (IllegalArgumentException | IllegalStateException | NullPointerException
                    | NoSuchElementException | ClassCastException | IndexOutOfBoundsException
                    | UncheckedIOException error) {
                publish(VerificationApp.event("RUN_END", null, null, error.toString(), false));
            } finally {
                synchronized (lock) {
                    running = false;
                }
                gate.endBatch();
            }
        });
        json(ex, 202, Map.of("accepted", true));
    }

    private void publish(Map<String, Object> event) {
        synchronized (lock) {
            events.add(Map.of("runId", runId, "seq", events.size() + 1, "event", event));
        }
    }
    private Map<String, Object> state() {
        return Map.of("runId", runId, "running", running, "events", List.copyOf(events));
    }

    private void stream(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, 0);
        long seenRun = -1;
        int seen = 0;
        boolean wasRunning = false;
        long heartbeat = System.nanoTime();
        try (OutputStream out = ex.getResponseBody()) {
            while (!closed) {
                Map<String, Object> snapshot = null;
                List<Map<String, Object>> delta = List.of();
                synchronized (lock) {
                    if (seenRun != runId || wasRunning != running) {
                        snapshot = state();
                    } else if (seen < events.size()) {
                        delta = List.copyOf(events.subList(seen, events.size()));
                    } else {
                        delta = List.of();
                    }
                    seenRun = runId;
                    seen = events.size();
                    wasRunning = running;
                }
                if (snapshot != null) {
                    sse(out, "state", snapshot);
                }
                for (Map<String, Object> event : delta) {
                    sse(out, "progress", event);
                }
                if (System.nanoTime() - heartbeat > 15_000_000_000L) {
                    sse(out, "ping", Map.of());
                    heartbeat = System.nanoTime();
                }
                Thread.sleep(100);
            }
        } catch (InterruptedException interrupted) {
            // 协作式结束 SSE，不恢复中断标志。
            return;
        } catch (IOException disconnected) {
            // 浏览器离开不影响后台批次。
        } finally {
            ex.close();
        }
    }

    private static void sse(OutputStream out, String name, Object body) throws IOException {
        out.write(("event: " + name + "\ndata: " + JSON.writeValueAsString(body) + "\n\n")
                .getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
    private static Map<String, String> query(String raw) {
        Map<String, String> result = new LinkedHashMap<>();
        if (raw != null) {
            for (String pair : raw.split("&")) {
                String[] parts = pair.split("=", 2);
                if (parts.length == 2) {
                    result.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
                }
            }
        }
        return result;
    }
    private static void json(HttpExchange ex, int code, Object body) throws IOException {
        send(ex, code, "application/json; charset=utf-8", JSON.writeValueAsBytes(body));
    }
    private static void send(HttpExchange ex, int code, String type, byte[] bytes) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (server != null) {
            server.stop(0);
        }
        workers.shutdownNow();
        app.close();
    }
}

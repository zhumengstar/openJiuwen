/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multimodal.audit;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 提额解控审核可视化界面的内嵌 HTTP 服务。
 *
 * <p>使用 JDK 内置 {@link HttpServer}，零新依赖。提供三个入口：
 * <ul>
 *   <li>{@code GET /}：返回前端单页 index.html</li>
 *   <li>{@code POST /audit}：接收输入 JSON，后台线程执行 {@link AuditPipeline}，返回 jobId</li>
 *   <li>{@code GET /audit/{jobId}/stream}：SSE 实时推送 5 步结果 / 报告 / 完成 / 错误</li>
 * </ul>
 *
 * <p>模型密钥通过 {@link AuditModelConfig} 从环境变量读取，不进前端。</p>
 *
 * @since 2026-09-07
 */
public class AuditServerMain {
    private static final Logger LOG = LoggerFactory.getLogger(AuditServerMain.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private static final int DEFAULT_PORT = 8080;

    private static final String INDEX_HTML_RESOURCE = "audit/web/index.html";

    private static final long JOB_RETENTION_MINUTES = 10L;

    private static final int MAX_EXECUTOR_THREADS = 64;

    private final AuditModelConfig config;

    private final ConcurrentHashMap<String, Job> jobs = new ConcurrentHashMap<>();

    private final ExecutorService executor = new ThreadPoolExecutor(0, MAX_EXECUTOR_THREADS,
            60L, TimeUnit.SECONDS, new SynchronousQueue<>());

    /** 兜底清理：任务结束后即使客户端从不连 SSE 流，Job 与上传图片也最多保留 10 分钟 */
    private final ScheduledExecutorService cleaner = new ScheduledThreadPoolExecutor(1);

    private final HttpServer server;

    /**
     * 构造HTTP服务实例。
     *
     * @param port 监听端口
     * @throws IOException 服务创建失败时抛出
     */
    public AuditServerMain(int port) throws IOException {
        this.config = AuditModelConfig.fromEnv();
        this.server = HttpServer.create(new InetSocketAddress(port), 0);
        this.server.createContext("/", this::dispatch);
        this.server.setExecutor(executor);
    }

    /**
     * 启动HTTP服务。
     */
    public void start() {
        server.start();
    }

    /**
     * 服务入口：解析端口参数并启动可视化界面。
     *
     * @param args 命令行参数，第一个参数为可选端口
     * @throws Exception 服务启动失败时抛出
     */
    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : DEFAULT_PORT;
        AuditServerMain app = new AuditServerMain(port);
        app.start();
        LOG.info("[AUDIT_SERVER] audit web UI started: http://localhost:{}/", port);
        LOG.info("[AUDIT_SERVER] textModel={} visionModel={}", app.config.getTextModel(), app.config.getVisionModel());
    }

    // ==================== 路由分发 ====================

    /**
     * 按路径与方法分发请求到对应处理器。
     *
     * @param exchange HTTP交换对象
     * @throws IOException IO异常
     */
    private void dispatch(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();

        if (("/".equals(path) || "/index.html".equals(path)) && "GET".equals(method)) {
            handleIndex(exchange);
        } else if ("/audit".equals(path) && "POST".equals(method)) {
            handleAudit(exchange);
        } else if (path.startsWith("/audit/") && path.endsWith("/stream") && "GET".equals(method)) {
            handleStream(exchange, path);
        } else {
            sendJson(exchange, 404, Map.of("error", "未找到路径: " + path));
        }
    }

    // ==================== 页面 ====================

    /**
     * 返回前端单页 index.html。
     *
     * @param exchange HTTP交换对象
     * @throws IOException IO异常
     */
    private void handleIndex(HttpExchange exchange) throws IOException {
        byte[] html = readIndexHtml();
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.sendResponseHeaders(200, html.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(html);
        }
    }

    /**
     * 读取classpath上的前端页面资源。
     *
     * @return 页面字节
     * @throws IOException 资源不存在或读取失败时抛出
     */
    private byte[] readIndexHtml() throws IOException {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(INDEX_HTML_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("资源不存在: " + INDEX_HTML_RESOURCE);
            }
            return in.readAllBytes();
        }
    }

    // ==================== 审核提交 ====================

    /**
     * 处理审核提交请求：解析输入、创建后台任务并返回 jobId。
     *
     * @param exchange HTTP交换对象
     * @throws IOException IO异常
     */
    private void handleAudit(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        Map<String, Object> input;
        try {
            input = MAPPER.readValue(new String(body, StandardCharsets.UTF_8), MAP_TYPE);
        } catch (IOException e) {
            sendJson(exchange, 400, Map.of("error", "输入 JSON 解析失败: " + e.getMessage()));
            return;
        }

        String jobId = UUID.randomUUID().toString().replace("-", "");
        Job job = new Job();
        jobs.put(jobId, job);

        String query;
        try {
            query = buildQuery(input, jobId);
        } catch (IOException e) {
            jobs.remove(jobId);
            sendJson(exchange, 400, Map.of("error", "输入处理失败: " + e.getMessage()));
            return;
        }

        AuditStepListener listener = buildListener(job);
        executor.submit(() -> {
            try {
                new AuditPipeline(config).run(query, listener);
            } catch (IllegalStateException e) {
                LOG.warn("[AUDIT_SERVER] job {} failed: {}", jobId, e.getMessage());
                // 错误事件已通过 onError 推送
            } finally {
                Map<String, Object> done = new LinkedHashMap<>();
                done.put("type", "done");
                job.events.offer(toJson(done));
                // 兜底清理：客户端若从不连 SSE 流，stream 的 finally 不会执行，
                // 这里到点强制移除 Job 并递归删除该任务上传的图片目录（磁盘泄漏一并处理）
                cleaner.schedule(() -> {
                    jobs.remove(jobId);
                    deleteUploadDir(jobId);
                }, JOB_RETENTION_MINUTES, TimeUnit.MINUTES);
            }
        });

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jobId", jobId);
        sendJson(exchange, 200, resp);
    }

    /**
     * 将前端提交的输入转换为 {@link AuditPipeline} 所需的标准 query JSON：
     * 上传的图片（base64）先落盘到临时目录，再与直接填写的路径合并为 images 数组。
     *
     * @param input 前端提交的输入
     * @param jobId 任务ID（用于隔离上传目录）
     * @return 标准 query JSON 字符串
     * @throws IOException 图片落盘失败时抛出
     */
    private String buildQuery(Map<String, Object> input, String jobId) throws IOException {
        List<String> images = new ArrayList<>();
        Object rawPaths = input.get("images");
        if (rawPaths instanceof List<?> list) {
            for (Object item : list) {
                images.add(String.valueOf(item));
            }
        }

        Object rawUploads = input.get("uploaded_images");
        if (rawUploads instanceof List<?> uploads && !uploads.isEmpty()) {
            Path uploadDir = Paths.get(System.getProperty("java.io.tmpdir"), "audit_uploads", jobId);
            Files.createDirectories(uploadDir);
            for (Object item : uploads) {
                if (item instanceof Map<?, ?> up) {
                    String name = sanitize(String.valueOf(up.get("name")));
                    String dataUrl = String.valueOf(up.get("data_url"));
                    byte[] bytes = decodeDataUrl(dataUrl);
                    Path target = uploadDir.resolve(name);
                    Files.write(target, bytes);
                    images.add(target.toAbsolutePath().toString());
                }
            }
        }

        Map<String, Object> query = new LinkedHashMap<>();
        query.put("images", images);
        query.put("risk_level", input.getOrDefault("risk_level", "普通"));
        query.put("control_duration_months", input.getOrDefault("control_duration_months", 3));
        query.put("applicant", input.getOrDefault("applicant", Map.of()));
        query.put("transactions", input.getOrDefault("transactions", List.of()));
        return MAPPER.writeValueAsString(query);
    }

    /**
     * 构造SSE事件监听器：将步骤/报告/错误事件序列化后放入任务事件队列。
     *
     * @param job 任务对象
     * @return 步骤回调监听器
     */
    private AuditStepListener buildListener(Job job) {
        AtomicInteger stepIndex = new AtomicInteger(0);
        return new AuditStepListener() {
            @Override
            public void onStep(String step, Map<String, Object> result) {
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("type", "step_result");
                ev.put("stepIndex", stepIndex.incrementAndGet());
                ev.put("step", step);
                ev.put("result", result == null ? Map.of() : result);
                job.events.offer(toJson(ev));
            }

            @Override
            public void onDone(Map<String, Object> report) {
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("type", "report");
                ev.put("report", report == null ? Map.of() : report);
                job.events.offer(toJson(ev));
            }

            @Override
            public void onError(Throwable error) {
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("type", "error");
                ev.put("message", error == null ? "未知错误" : String.valueOf(error.getMessage()));
                job.events.offer(toJson(ev));
            }
        };
    }

    // ==================== SSE 流式推送 ====================

    /**
     * 处理SSE流式推送请求：按任务ID推送事件直到完成。
     *
     * @param exchange HTTP交换对象
     * @param path     请求路径（/audit/{jobId}/stream）
     * @throws IOException IO异常
     */
    private void handleStream(HttpExchange exchange, String path) throws IOException {
        String prefix = "/audit/";
        String suffix = "/stream";
        String jobId = path.substring(prefix.length(), path.length() - suffix.length());
        Job job = jobs.get(jobId);
        if (job == null) {
            sendJson(exchange, 404, Map.of("error", "任务不存在或已结束: " + jobId));
            return;
        }

        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.getResponseHeaders().set("Connection", "keep-alive");
        exchange.sendResponseHeaders(200, 0); // chunked

        OutputStream out = exchange.getResponseBody();
        try {
            while (true) {
                String ev = job.events.poll(30, TimeUnit.SECONDS);
                if (ev == null) {
                    out.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    continue;
                }
                out.write(("data: " + ev + "\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();

                Map<String, Object> parsed = MAPPER.readValue(ev, MAP_TYPE);
                if ("done".equals(String.valueOf(parsed.get("type")))) {
                    break;
                }
            }
        } catch (InterruptedException e) {
            LOG.warn("[AUDIT_SERVER] stream interrupted for job {}", jobId);
        } finally {
            jobs.remove(jobId);
            exchange.close();
        }
    }

    // ==================== 工具方法 ====================

    /**
     * 以JSON格式写回HTTP响应。
     *
     * @param exchange HTTP交换对象
     * @param code     HTTP状态码
     * @param obj      响应对象
     * @throws IOException IO异常
     */
    private void sendJson(HttpExchange exchange, int code, Object obj) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(obj);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /**
     * 将对象序列化为JSON字符串（失败时返回空对象字符串）。
     *
     * @param obj 待序列化对象
     * @return JSON字符串
     */
    private String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (IOException e) {
            return "{}";
        }
    }

    /**
     * 解码base64 data URL为字节。
     *
     * @param dataUrl data URL字符串
     * @return 图片字节
     */
    private byte[] decodeDataUrl(String dataUrl) {
        int comma = dataUrl.indexOf(',');
        if (comma < 0) {
            throw new IllegalArgumentException("非法 data_url 格式");
        }
        return Base64.getDecoder().decode(dataUrl.substring(comma + 1));
    }

    /**
     * 清理文件名中的路径分隔符与上跳片段。
     *
     * @param name 原始文件名
     * @return 安全文件名
     */
    private String sanitize(String name) {
        String n = (name == null || name.isBlank()) ? "image" : name;
        return n.replace("\\", "_").replace("/", "_").replace("..", "_");
    }

    /**
     * 递归删除该任务上传的图片临时目录（目录不存在则忽略）。
     *
     * @param jobId 任务ID
     */
    private static void deleteUploadDir(String jobId) {
        Path dir = Paths.get(System.getProperty("java.io.tmpdir"), "audit_uploads", jobId);
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 删除失败不影响主流程，下次进程重启或系统清 tmp 时兜底
                }
            });
        } catch (IOException notExist) {
            // 目录不存在（该任务没有上传图片），无需处理
        }
    }

    private static final class Job {
        final BlockingQueue<String> events = new LinkedBlockingQueue<>();
    }
}

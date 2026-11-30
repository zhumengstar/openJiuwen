/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.concurrency.acceptance.support;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * 拉起/停止单个 SUT（concurrency-agent-runtime）的生命周期管理。工作目录设为 demo 根目录，
 * 使服务的 {@code optional:file:./application-concurrency_local.yml} 正确解析。
 *
 * @since 0.1.0
 */
public final class SutStack implements AutoCloseable {
    /**
     * 被测 SUT 端口。
     */
    public static final String SUT_PORT = "18210";

    private static final Duration HEALTH_TIMEOUT = Duration.ofMinutes(3);

    private final Path root;
    private final Path logDir;
    private final Integer maxConcurrentTasks;
    private Process process;
    private Path logFile;

    /**
     * 以默认配置启动 SUT（{@code max-concurrent-tasks} 由 {@code application.yml} 的默认值决定）。
     *
     * @param root
     *            demo 根目录
     */
    public SutStack(Path root) {
        this(root, null);
    }

    /**
     * 以指定 {@code max-concurrent-tasks} 启动 SUT。
     *
     * @param root
     *            demo 根目录
     * @param maxConcurrentTasks
     *            {@code CONCURRENCY_MAX_TASKS} 覆盖值；传 {@code null} 表示使用默认值
     */
    public SutStack(Path root, Integer maxConcurrentTasks) {
        this.root = root;
        this.logDir = root.resolve("target").resolve("sut-logs");
        this.maxConcurrentTasks = maxConcurrentTasks;
    }

    /**
     * SUT 日志文件路径（供 LogTailProbe 使用）。
     *
     * @return SUT 日志文件路径
     */
    public Path logFile() {
        return logFile;
    }

    /**
     * 启动 SUT 并等待 {@code /health} 就绪。
     */
    public void start() {
        Path jar = root.resolve("concurrency-agent-runtime").resolve("target")
                .resolve("concurrency-agent-runtime-0.1.0.jar");
        if (!Files.exists(jar)) {
            throw new IllegalStateException("missing SUT jar (run `mvn package` first): " + jar);
        }
        logFile = logDir.resolve("concurrency-agent.log");
        try {
            Files.createDirectories(logDir);
            ProcessBuilder builder = new ProcessBuilder(javaExecutable(), "-jar", jar.toString());
            if (maxConcurrentTasks != null) {
                builder.environment().put("CONCURRENCY_MAX_TASKS", String.valueOf(maxConcurrentTasks));
            }
            builder.directory(root.toFile());
            builder.redirectOutput(logFile.toFile());
            builder.redirectErrorStream(true);
            process = builder.start();
        } catch (IOException e) {
            throw new IllegalStateException("failed to start SUT", e);
        }
        waitForHealth();
    }

    private void waitForHealth() {
        String url = "http://127.0.0.1:" + SUT_PORT + "/health";
        long deadline = System.currentTimeMillis() + HEALTH_TIMEOUT.toMillis();
        while (System.currentTimeMillis() < deadline) {
            if (process != null && !process.isAlive()) {
                throw new IllegalStateException("SUT exited before health check; see " + logFile);
            }
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(3)).GET()
                        .build();
                HttpResponse<String> response = HttpClient.newHttpClient().send(request,
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200 && response.body().contains("\"status\":\"healthy\"")) {
                    return;
                }
            } catch (IOException | InterruptedException ignored) {
                // 尚未就绪，继续轮询
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException ignored) {
                break;
            }
        }
        throw new IllegalStateException("SUT did not become healthy at " + url);
    }

    /**
     * 停止 SUT（故障注入 / 清理用）。
     */
    public void stop() {
        if (process == null) {
            return;
        }
        process.destroy();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException ignored) {
            process.destroyForcibly();
        }
    }

    @Override
    public void close() {
        stop();
    }

    private static String javaExecutable() {
        String binary = System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", binary).toString();
    }
}
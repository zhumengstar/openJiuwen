/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.edpasandbox.support;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 拉起/停止 edp-agent-engine fat jar（SUT）的生命周期管理。工作目录设为 engine 的
 * 上级（demo 根），使 {@code deep-agent.scenario-home} 等相对路径正确解析。
 *
 * <p>环境变量注入 FEAT-049 沙箱契约：{@code EDPA_SANDBOX_ENABLED=true}、
 * {@code EDPA_SANDBOX_SERVICE_URL}=FakeJiuwenBox 地址、{@code EDPA_SANDBOX_FALLBACK_MODE}=fail|local-execute，
 * 以及 {@code EDP_AGENT_MODEL_API_KEY}/{@code EDP_AGENT_MODEL_BASE_URL} 等 LLM 连接信息。</p>
 *
 * @since 0.1.2
 */
public final class SutStack implements AutoCloseable {
    /** SUT 服务监听的默认端口。 */
    public static final String DEFAULT_PORT = "8190";

    private static final Duration HEALTH_TIMEOUT = Duration.ofMinutes(3);

    private final Path engineJar;
    private final Path workDir;
    private final Path logFile;
    private final Map<String, String> baseEnv = new LinkedHashMap<>();
    private Process process;

    public SutStack(Path engineJar, Path workDir, Path logFile) {
        this.engineJar = engineJar;
        this.workDir = workDir;
        this.logFile = logFile;
    }

    /**
     * 设置基础环境变量（所有 start/restart 共享，具体场景可再覆盖）。
     *
     * @param env 额外基础环境变量
     * @return 当前实例（支持链式调用）
     */
    public SutStack withBaseEnv(Map<String, String> env) {
        this.baseEnv.putAll(env);
        return this;
    }

    public Path logFile() {
        return logFile;
    }

    /**
     * 以给定 env（叠加 baseEnv）拉起 SUT，等待 /health 就绪。
     *
     * @param env 额外环境变量（覆盖 baseEnv）
     */
    public void start(Map<String, String> env) {
        Map<String, String> effective = new LinkedHashMap<>(baseEnv);
        effective.putAll(env);
        effective.putIfAbsent("SERVER_PORT", DEFAULT_PORT);
        if (!Files.exists(engineJar)) {
            throw new IllegalStateException(
                    "missing SUT jar (run `mvn package` in edp-agent-java first): " + engineJar);
        }
        try {
            Files.createDirectories(logFile.getParent());
            List<String> command = new ArrayList<>();
            command.add(javaExecutable());
            command.add("-jar");
            command.add(engineJar.toString());
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.environment().putAll(effective);
            builder.directory(workDir.toFile());
            builder.redirectOutput(logFile.toFile());
            builder.redirectErrorStream(true);
            process = builder.start();
        } catch (IOException e) {
            throw new IllegalStateException("failed to start edp-agent-engine", e);
        }
        waitForHealth();
    }

    /**
     * 停止 SUT。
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
        process = null;
    }

    /**
     * 以新 env 重启（F 族切换降级策略 / 注入启动期故障用）。
     *
     * @param env 叠加 baseEnv 的额外环境变量
     */
    public void restart(Map<String, String> env) {
        stop();
        start(env);
    }

    private void waitForHealth() {
        String url = "http://127.0.0.1:" + baseEnv.getOrDefault("SERVER_PORT", DEFAULT_PORT) + "/health";
        HttpClient client = HttpClient.newHttpClient();
        long deadline = System.currentTimeMillis() + HEALTH_TIMEOUT.toMillis();
        while (System.currentTimeMillis() < deadline) {
            if (process != null && !process.isAlive()) {
                throw new IllegalStateException("edp-agent-engine exited before health check; see " + logFile);
            }
            try {
                HttpRequest request =
                        HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(3)).GET().build();
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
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
        throw new IllegalStateException("edp-agent-engine did not become healthy at " + url);
    }

    private static String javaExecutable() {
        String binary = System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", binary).toString();
    }

    @Override
    public void close() {
        stop();
    }
}
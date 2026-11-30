/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.client.api.InvocationMode;
import com.openjiuwen.client.api.ObservationTimeoutException;
import com.openjiuwen.client.runtimeverify.RuntimeVerificationApp;
import com.openjiuwen.client.transport.a2a.A2aTransportException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.logging.ConsoleHandler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.stream.Collectors;

/**
 * Java SDK 双端点验收入口。CLI 与网页复用同一套场景。
 *
 * @since 2026-07-27
 */
public final class VerificationApp implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Logger LOG = console(VerificationApp.class);

    final RuntimeVerificationApp runtime;
    private final String runtimeUrl;
    private final String gatewayUrl;

    public VerificationApp(String runtimeUrl, String gatewayUrl) {
        this.runtimeUrl = runtimeUrl;
        this.gatewayUrl = gatewayUrl;
        runtime = new RuntimeVerificationApp(runtimeUrl);
    }

    static VerificationApp configured() {
        return new VerificationApp(System.getenv().getOrDefault("AGENT_RUNTIME_URL", "http://127.0.0.1:19090"),
                System.getenv().getOrDefault("AGENT_GATEWAY_URL", "http://127.0.0.1:8080"));
    }

    /**
     * 创建只输出正文的控制台日志。
     *
     * @param owner 日志名称所属类型
     * @return 已绑定控制台 Handler 的日志
     */
    static Logger console(Class<?> owner) {
        Logger logger = Logger.getLogger(owner.getName());
        if (logger.getHandlers().length > 0) {
            return logger;
        }
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.INFO);
        ConsoleHandler handler = new ConsoleHandler();
        handler.setLevel(Level.ALL);
        handler.setFormatter(new SimpleFormatter() {
            @Override
            public String format(LogRecord record) {
                return record.getMessage() + System.lineSeparator();
            }
        });
        logger.addHandler(handler);
        return logger;
    }

    public static void main(String[] args) throws Exception {
        if (Arrays.asList(args).contains("--cli")) {
            String mode = Arrays.stream(args).filter(arg -> arg.startsWith("--mode="))
                    .map(arg -> arg.substring(7)).findFirst().orElse("all");
            int code;
            try (VerificationApp app = configured()) {
                code = app.execute(app.select(mode, Set.of()), event -> {
                    if (LOG.isLoggable(Level.INFO)) {
                        LOG.info(JSON.valueToTree(event).toString());
                    }
                });
            } catch (IllegalArgumentException error) {
                String detail = error.getMessage() == null ? error.toString() : error.getMessage();
                if (LOG.isLoggable(Level.SEVERE)) {
                    LOG.severe(detail);
                }
                code = 2;
            }
            // 资源已关闭。halt 保留 0/1/2 退出码，且不跑 shutdown hook。
            Runtime.getRuntime().halt(code);
        } else {
            VerificationUiServer.main(args);
        }
    }

    public record Scenario(String id, String mode, String title, String summary) {
        // 场景目录项，字段即全部状态。
    }

    /**
     * 返回 Runtime 与 Gateway 的全部场景目录。
     *
     * @return 按 Runtime、Gateway 顺序排列的场景
     */
    public List<Scenario> catalog() {
        List<Scenario> result = new ArrayList<>();
        for (Map<String, String> spec : RuntimeVerificationApp.catalog()) {
            result.add(new Scenario("runtime/" + spec.get("id"), "RUNTIME", spec.get("title"),
                    spec.get("description")));
        }
        for (CloudClientVerification.ScenarioSpec spec : CloudClientVerification.catalog()) {
            result.add(new Scenario("gateway/" + spec.id(), "GATEWAY", spec.title(), spec.summary()));
        }
        return List.copyOf(result);
    }

    List<Map<String, String>> targets() {
        return List.of(Map.of("mode", "RUNTIME", "endpoint", runtimeUrl),
                Map.of("mode", "GATEWAY", "endpoint", gatewayUrl));
    }

    List<Scenario> select(String mode, Set<String> ids) {
        if (!Set.of("all", "runtime", "gateway").contains(mode)) {
            throw new IllegalArgumentException("未知端点模式");
        }
        List<Scenario> catalog = catalog();
        if (!catalog.stream().map(Scenario::id).collect(Collectors.toSet()).containsAll(ids)) {
            throw new IllegalArgumentException("未知场景");
        }
        List<Scenario> selected = catalog.stream().filter(s -> ids.isEmpty() || ids.contains(s.id()))
                .filter(s -> "all".equals(mode) || s.mode().equalsIgnoreCase(mode)).toList();
        if (selected.isEmpty()) {
            throw new IllegalArgumentException("没有可执行的场景");
        }
        return selected;
    }

    int execute(List<Scenario> selected, Consumer<Map<String, Object>> emit) {
        emit.accept(event("RUN_START", null, null, "开始 " + selected.size() + " 个场景", null));
        boolean allOk = true;
        for (String mode : List.of("RUNTIME", "GATEWAY")) {
            List<Scenario> suite = selected.stream().filter(s -> mode.equals(s.mode())).toList();
            if (suite.isEmpty()) {
                continue;
            }
            emit.accept(event("SUITE_START", mode, null, mode + " 开始验证", null));
            boolean ok;
            try {
                checkEndpoint(mode);
                ok = "RUNTIME".equals(mode) ? runRuntime(suite, emit) : runGateway(suite, emit);
            } catch (IOException | InterruptedException | IllegalArgumentException
                    | IllegalStateException | NoSuchElementException | ClassCastException
                    | IndexOutOfBoundsException | UncheckedIOException | CompletionException
                    | A2aTransportException | ObservationTimeoutException error) {
                ok = false;
                for (Scenario scenario : suite) {
                    emit.accept(event("CHECK", mode, scenario.id(), "环境或套件错误：" + error, false));
                    emit.accept(event("SCENARIO_END", mode, scenario.id(), "未完成", false));
                }
            }
            allOk &= ok;
            emit.accept(event("SUITE_END", mode, null, mode + (ok ? " 全部通过" : " 存在失败"), ok));
        }
        emit.accept(event("RUN_END", null, null, allOk ? "本批次全部通过" : "本批次存在失败", allOk));
        return allOk ? 0 : 1;
    }

    private void checkEndpoint(String mode) throws IOException, InterruptedException {
        boolean direct = "RUNTIME".equals(mode);
        String base = (direct ? runtimeUrl : gatewayUrl).replaceAll("/+$", "").replaceAll("/a2a$", "");
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + (direct ? "/admin/health" : "/a2a")))
                .timeout(Duration.ofSeconds(5));
        if (direct) {
            request.GET();
        } else {
            request.POST(HttpRequest.BodyPublishers.ofString("{}"));
        }
        HttpResponse<Void> response = HttpClient.newHttpClient()
                .send(request.build(), HttpResponse.BodyHandlers.discarding());
        int expected = direct ? 200 : 401;
        if (response.statusCode() != expected) {
            throw new IllegalStateException(mode + " mock 探测应返回 " + expected + "，实际 " + response.statusCode());
        }
    }

    private boolean runGateway(List<Scenario> suite, Consumer<Map<String, Object>> emit) {
        Set<String> ids = suite.stream().map(s -> s.id().substring("gateway/".length())).collect(Collectors.toSet());
        return new CloudClientVerification(gatewayUrl).runWithProgress(progress -> {
            if (progress.kind() == VerificationProgress.Kind.RUN_START
                    || progress.kind() == VerificationProgress.Kind.RUN_END) {
                return;
            }
            emit.accept(event(progress.kind().name(), "GATEWAY",
                    progress.scenarioId() == null ? null : "gateway/" + progress.scenarioId(),
                    progress.message(), progress.ok()));
        }, ids) == 0;
    }

    private boolean runRuntime(List<Scenario> suite, Consumer<Map<String, Object>> emit) {
        boolean allOk = true;
        for (Scenario scenario : suite) {
            String id = scenario.id().substring("runtime/".length());
            Map<String, String> spec = RuntimeVerificationApp.catalog().stream()
                    .filter(s -> id.equals(s.get("id")))
                    .findFirst()
                    .orElseThrow();
            InvocationMode mode = InvocationMode.valueOf(spec.getOrDefault("mode",
                    "mode-unavailable".equals(id) ? "BLOCKING" : "STREAMING"));
            emit.accept(event("SCENARIO_START", "RUNTIME", scenario.id(), scenario.title(), null));
            JsonNode run = JSON.valueToTree(runtime.executeScenario(id, mode));
            // 原调试器返回运行记录；批次入口显式核对预期业务状态，不能把异常用例的 FAILED 一律当成功。
            JsonNode snapshot = run.path("snapshot");
            String state = snapshot.path("state").asText();
            boolean ok = !"FAILED".equals(run.path("status").asText());
            if ("runtime-create-unknown".equals(id)) {
                // Java 既有语义与 TS 不同：创建未拿到 taskId 时本地以该错误结束。
                ok &= "FAILED".equals(state) && "CREATE_FAILED_NO_TASK_ID".equals(snapshot.path("errorCode").asText());
            } else if ("input-status-incomplete".equals(id)) {
                ok &= "OBSERVED".equals(run.path("status").asText()) && "INPUT_REQUIRED".equals(state);
            } else {
                ok &= "COMPLETED".equals(state);
            }
            if ("client-tool".equals(id)) {
                ok &= run.path("toolExecutions").asInt() == 1;
            }
            emit.accept(event("CHECK", "RUNTIME", scenario.id(), "status=" + run.path("status").asText()
                    + ", taskState=" + state
                    + (snapshot.path("errorCode").isTextual()
                            ? ", errorCode=" + snapshot.path("errorCode").asText() : "")
                    + (run.path("error").isNull() ? "" : ", " + run.path("error").asText()), ok));
            Map<String, Object> detail = event("DETAIL", "RUNTIME", scenario.id(), "Runtime 运行记录", null);
            detail.put("run", run);
            emit.accept(detail);
            emit.accept(event("SCENARIO_END", "RUNTIME", scenario.id(), ok ? "通过" : "失败", ok));
            allOk &= ok;
        }
        return allOk;
    }

    static Map<String, Object> event(String kind, String mode, String id, String message, Boolean ok) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("kind", kind);
        if (mode != null) {
            result.put("mode", mode);
        }
        if (id != null) {
            result.put("scenarioId", id);
        }
        if (message != null) {
            result.put("message", message);
        }
        if (ok != null) {
            result.put("ok", ok);
        }
        return result;
    }

    @Override
    public void close() {
        runtime.close();
    }
}

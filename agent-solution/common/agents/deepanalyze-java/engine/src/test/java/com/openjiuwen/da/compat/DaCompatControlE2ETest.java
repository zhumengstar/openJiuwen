/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.DeepAnalyzeApplication;
import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.exception.AgentExecutionException;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * DA 控制面端点 E2E：取消、中断回答、同步执行、状态查询、
 * 任务列表、健康检查；技能读面的数据面缺失 503；provider 探测读宿主配置面
 * （数据面读方退役后，未知 id 返回 404），错误体与 DA 同源。
 *
 * @since 0.1.1
 */
@SpringBootTest(classes = {DeepAnalyzeApplication.class, DaCompatControlE2ETest.ControlExecutorConfig.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"deepanalyze.model.backend.client_provider=openai",
                "deepanalyze.model.backend.api_key=e2e-test-key",
                "deepanalyze.model.backend.base_url=http://127.0.0.1:9",
                "openjiuwen.service.middleware.checkpointer.type=in_memory",
                "openjiuwen.service.external.sandbox.enabled=false",
                "openjiuwen.service.middleware.skillhub.runtime-access.enabled=false",
                "deepanalyze.compat.require-session-binding=false"})
class DaCompatControlE2ETest {
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(15);

    @LocalServerPort
    private int port;

    @Test
    void cancel_runningTask_emitsCancelledGroupAndSettlesStatus() throws Exception {
        // Given：slow 任务在跑（周期推 content chunk）
        String taskId;
        try (InputStream stream = postSse("/api/agents/run-stream",
                "{\"sessionId\":\"sess-ctl\",\"input\":\"script:slow\"}");
                BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            List<String> firstLines = readLines(reader, 9);
            taskId = firstLines.stream().filter(line -> line.startsWith("id: ")).findFirst()
                    .map(line -> line.substring(4, line.lastIndexOf('-'))).orElseThrow();
            // When：取消
            HttpResponse<String> cancel = postJson("/api/agents/cancel/" + taskId, "{}");
            // Then：DA 同源受理响应
            assertThat(cancel.statusCode()).isEqualTo(200);
            assertThat(cancel.body()).contains("\"status\":\"cancelled\"");
            // Then：事件流出现 cancelled + done(cancelled) 后关流
            String rest = readUntilClose(reader);
            assertThat(rest).contains("event: cancelled");
            assertThat(rest).contains("\"status\":\"cancelled\"");
        }
        // Then：状态查询为 cancelled
        HttpResponse<String> status = get("/api/agents/status/" + taskId);
        assertThat(status.body()).contains("\"status\":\"cancelled\"");
    }

    @Test
    void cancel_unknownOrTerminalTask_returns404() throws Exception {
        // Given / When
        HttpResponse<String> response = postJson("/api/agents/cancel/no-such-task", "{}");
        // Then：DA 同源错误体
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).contains("Task not found or not running");
    }

    @Test
    void answer_pendingQuestion_continuesSameTaskStream() throws Exception {
        // Given：同步执行遇 ask_user 中断，转待答
        HttpResponse<String> sync = postJson("/api/agents/run",
                "{\"sessionId\":\"sess-ask\",\"input\":\"script:ask\"}");
        assertThat(sync.statusCode()).isEqualTo(200);
        assertThat(sync.body()).contains("\"status\":\"awaiting_answer\"");
        String taskId = extractJsonString(sync.body(), "taskId");
        // When：回答
        HttpResponse<String> answered = postJson("/api/agents/answer/" + taskId, "{\"answer\":\"选 A\"}");
        // Then：DA 同源响应
        assertThat(answered.statusCode()).isEqualTo(200);
        assertThat(answered.body()).contains("\"status\":\"answered\"");
        Thread.sleep(1_000L);
        // Then：重连回放可见续跑事件且 seq 连续到 done
        String replay = readFully("/api/agents/stream/" + taskId);
        assertThat(replay).contains("event: ask_user");
        assertThat(replay).contains("续跑完成");
        assertThat(replay).contains("event: done");
        // Then：状态查询为 completed
        assertThat(get("/api/agents/status/" + taskId).body()).contains("\"status\":\"completed\"");
    }

    @Test
    void answer_noPendingQuestion_returns404AndBlankReturns400() throws Exception {
        // Given / When：无待答问题
        HttpResponse<String> noPending = postJson("/api/agents/answer/no-such-task", "{\"answer\":\"x\"}");
        // Then：DA 同源
        assertThat(noPending.statusCode()).isEqualTo(404);
        assertThat(noPending.body()).contains("No pending question for this task");
        // When：answer 缺失
        HttpResponse<String> blank = postJson("/api/agents/answer/no-such-task", "{}");
        // Then
        assertThat(blank.statusCode()).isEqualTo(400);
        assertThat(blank.body()).contains("answer is required");
    }

    @Test
    void inject_withoutLiveAgent_returns404AndBlankReturns400() throws Exception {
        // Given：happy 任务秒完，无存活 Agent 实例
        String body = readFullyPost("/api/agents/run-stream",
                "{\"sessionId\":\"sess-inj\",\"input\":\"script:happy\"}");
        String taskId = body.lines().filter(line -> line.startsWith("id: ")).findFirst()
                .map(line -> line.substring(4, line.lastIndexOf('-'))).orElseThrow();
        // When / Then：DA 同源 404
        HttpResponse<String> response = postJson("/api/agents/inject/" + taskId, "{\"message\":\"改方向\"}");
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).contains("Task not found or already completed");
        // When / Then：message 缺失 400
        assertThat(postJson("/api/agents/inject/" + taskId, "{}").statusCode()).isEqualTo(400);
    }

    @Test
    void runSync_happyPath_aggregatesResult() throws Exception {
        // Given / When
        HttpResponse<String> response = postJson("/api/agents/run",
                "{\"sessionId\":\"sess-sync\",\"input\":\"script:happy\"}");
        // Then：聚合结果（output/turnsUsed/usage/toolCalls 在场）
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"completed\"");
        assertThat(response.body()).contains("\"output\":\"同步答案\"");
        assertThat(response.body()).contains("\"turnsUsed\":1");
        assertThat(response.body()).contains("\"total_tokens\":21");
        assertThat(response.body()).contains("\"toolCalls\"");
    }

    @Test
    void runSync_failedTask_returns500WithNullTaskId() throws Exception {
        // Given / When
        HttpResponse<String> response = postJson("/api/agents/run",
                "{\"sessionId\":\"sess-boom\",\"input\":\"script:boom\"}");
        // Then：DA 同源失败形态
        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.body()).contains("\"taskId\":null");
        assertThat(response.body()).contains("\"status\":\"failed\"");
    }

    @Test
    void statusAndTasks_queryRegistrySnapshots() throws Exception {
        // Given：跑完一个 happy 任务
        String body = readFullyPost("/api/agents/run-stream",
                "{\"sessionId\":\"sess-list\",\"input\":\"script:happy\"}");
        String taskId = body.lines().filter(line -> line.startsWith("id: ")).findFirst()
                .map(line -> line.substring(4, line.lastIndexOf('-'))).orElseThrow();
        Thread.sleep(500L);
        // When / Then：状态快照为 DA taskToResponse 投影
        HttpResponse<String> status = get("/api/agents/status/" + taskId);
        assertThat(status.statusCode()).isEqualTo(200);
        assertThat(status.body()).contains("\"id\":\"" + taskId + "\"")
                .contains("\"sessionId\":\"sess-list\"").contains("\"status\":\"completed\"")
                .contains("\"agentType\":\"general\"");
        // When / Then：会话任务列表含该任务
        HttpResponse<String> tasks = get("/api/agents/tasks/sess-list");
        assertThat(tasks.statusCode()).isEqualTo(200);
        assertThat(tasks.body()).contains(taskId);
        // When / Then：未知任务 404
        assertThat(get("/api/agents/status/no-such-task").statusCode()).isEqualTo(404);
    }

    @Test
    void runStream_conversationBusy_settlesFailedTerminalGroup() throws Exception {
        // Given / When：任务体抛出会话忙异常
        String body = readFullyPost("/api/agents/run-stream",
                "{\"sessionId\":\"sess-busy\",\"input\":\"script:busy\"}");
        // Then：流内落定 error+done{failed} 终态组（不再悬挂到容器超时）
        assertThat(body).contains("event: error").contains("event: done")
                .contains("\"status\":\"failed\"").contains("ENGINE_BUSY");
        String taskId = body.lines().filter(line -> line.startsWith("id: ")).findFirst()
                .map(line -> line.substring(4, line.lastIndexOf('-'))).orElseThrow();
        // Then：状态查询为 failed（拒绝必须被表达，不得永久 running）
        assertThat(get("/api/agents/status/" + taskId).body()).contains("\"status\":\"failed\"");
    }

    @Test
    void daRouteAliases_messageAndTask_keyContractMatchesDesignNames() throws Exception {
        // Given：同步执行遇 ask_user 中断，转待答
        HttpResponse<String> sync = postJson("/api/agents/run",
                "{\"sessionId\":\"sess-alias\",\"input\":\"script:ask\"}");
        String taskId = extractJsonString(sync.body(), "taskId");
        // When：DA 同源路由 /agent/message 回答
        HttpResponse<String> answered = postJson("/api/agents/message/" + taskId, "{\"answer\":\"选 B\"}");
        // Then：与设计定名路由响应同形态
        assertThat(answered.statusCode()).isEqualTo(200);
        assertThat(answered.body()).contains("\"status\":\"answered\"");
        // When / Then：DA 同源路由 /agent/task 轮询至 completed（带超时，不固定 sleep）
        HttpResponse<String> status = awaitTaskStatus("/api/agents/task/" + taskId, "completed", 10_000L);
        assertThat(status.statusCode()).isEqualTo(200);
        assertThat(status.body()).contains("\"id\":\"" + taskId + "\"")
                .contains("\"status\":\"completed\"");
        // When / Then：负路径同纪律（404 状态码与错误体文案均与设计定名路由一致）
        HttpResponse<String> noPending = postJson("/api/agents/message/no-such-task", "{\"answer\":\"x\"}");
        assertThat(noPending.statusCode()).isEqualTo(404);
        assertThat(noPending.body()).contains("No pending question for this task");
        assertThat(get("/api/agents/task/no-such-task").statusCode()).isEqualTo(404);
    }

    private HttpResponse<String> awaitTaskStatus(String path, String expectedStatus, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        HttpResponse<String> latest = get(path);
        while (!latest.body().contains("\"status\":\"" + expectedStatus + "\"")
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(100L);
            latest = get(path);
        }
        return latest;
    }

    @Test
    void skills_withoutDataPlane503_providerProbe_unknownHostProvider404() throws Exception {
        // Given：未配置共享 PG、宿主未配置 providers
        // When / Then：技能读面 503（技能存 own PG 数据面）
        HttpResponse<String> skills = get("/api/agents/skills");
        assertThat(skills.statusCode()).isEqualTo(503);
        assertThat(skills.body()).contains("shared PG data plane not configured");
        // provider 探测读宿主配置面（不再依赖 settings 表/
        // 数据面缺席）：未知 provider id＝404（与团队 404 判定同源语义）
        assertThat(postJson("/api/agents/providers/p1/test", "{}").statusCode()).isEqualTo(404);
    }

    @Test
    void healthAndReady_probeEndpoints() throws Exception {
        // Given / When：/health 由 runtime 既有 probe 控制器承载
        HttpResponse<String> health = get("/health");
        // Then
        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(health.body()).contains("\"status\":\"healthy\"");
        // When：就绪检查（模型配置在场，PG/媒体/工具注册表未启用不拖垮就绪）
        HttpResponse<String> ready = get("/ready");
        // Then
        assertThat(ready.statusCode()).isEqualTo(200);
        assertThat(ready.body()).contains("\"status\":\"ready\"");
        assertThat(ready.body()).contains("\"model\":\"up\"");
    }

    private InputStream postSse(String path, String json) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path)).timeout(READ_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build();
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    private String readFullyPost(String path, String json) throws Exception {
        try (InputStream stream = postSse(path, json)) {
            return readUntilClose(stream);
        }
    }

    private String readFully(String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path)).timeout(READ_TIMEOUT).GET().build();
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        try (InputStream stream = response.body()) {
            return readUntilClose(stream);
        }
    }

    private List<String> readLines(BufferedReader reader, int count) throws Exception {
        List<String> lines = new ArrayList<>();
        String line;
        while (lines.size() < count && (line = reader.readLine()) != null) {
            lines.add(line);
        }
        return lines;
    }

    private String readUntilClose(BufferedReader reader) throws Exception {
        StringBuilder text = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            text.append(line).append('\n');
        }
        return text.toString();
    }

    private String readUntilClose(InputStream stream) throws Exception {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            return readUntilClose(reader);
        }
    }

    private HttpResponse<String> postJson(String path, String json) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path)).timeout(READ_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path)).timeout(READ_TIMEOUT).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String extractJsonString(String body, String key) {
        String marker = "\"" + key + "\":\"";
        int start = body.indexOf(marker) + marker.length();
        return body.substring(start, body.indexOf('"', start));
    }

    /** 控制面脚本执行器：happy/slow/ask/boom 四种脚本 + 续跑（无 script 前缀）形态。 */
    @TestConfiguration
    static class ControlExecutorConfig {
        @Bean
        DaTaskExecutor controlDaTaskExecutor() {
            return (DaTaskExecution execution) -> {
                String input = inputOf(execution.request());
                dispatch(input, execution);
                DaHandlerTaskExecutor.settle(execution);
            };
        }

        private static void dispatch(String input, DaTaskExecution execution) {
            if ("script:slow".equals(input)) {
                runSlow(execution);
            } else if ("script:ask".equals(input)) {
                runAsk(execution);
            } else if ("script:boom".equals(input)) {
                push(execution.translator().onStreamError(new IllegalStateException("model timeout reached")),
                        execution);
            } else if ("script:busy".equals(input)) {
                // 任务体执行期抛出 ext 会话槽位忙拒绝异常——直接逸出任务体
                throw new AgentExecutionException(
                        "Conversation busy: another task is still running for this conversation",
                    new AgentFailureDescriptor("CONVERSATION_BUSY", null, true), null);
            } else if ("script:happy".equals(input)) {
                runHappy(execution);
            } else {
                runContinuation(execution);
            }
        }

        private static void runHappy(DaTaskExecution execution) {
            DaEventTranslator translator = execution.translator();
            push(translator.onChunk(chunk("llm_output", 0, Map.of("content", "同步"))), execution);
            push(translator.onChunk(chunk("tool_call", 0, toolPayload("read_file", null))), execution);
            push(translator.onChunk(chunk("tool_result", 0, toolPayload("read_file", "内容"))), execution);
            push(translator.onChunk(chunk("llm_usage", 0,
                    Map.of("usage_metadata", Map.of("input_tokens", 14, "output_tokens", 7)))), execution);
            push(translator.onChunk(chunk("answer", 0, Map.of("output", "同步答案"))), execution);
            push(translator.onStreamClosed(), execution);
        }

        private static void runSlow(DaTaskExecution execution) {
            DaEventTranslator translator = execution.translator();
            for (int round = 0; round < 100; round++) {
                if (execution.record().isCancelRequested()) {
                    push(translator.onCancelled(), execution);
                    return;
                }
                push(translator.onChunk(chunk("llm_output", round, Map.of("content", "片段" + round))), execution);
                sleepQuietly(50L);
            }
            push(translator.onChunk(chunk("answer", 100, Map.of("output", "慢任务完成"))), execution);
            push(translator.onStreamClosed(), execution);
        }

        private static void runAsk(DaTaskExecution execution) {
            DaEventTranslator translator = execution.translator();
            push(translator.onChunk(chunk("llm_output", 0, Map.of("content", "需要确认"))), execution);
            Map<String, Object> interrupt = new LinkedHashMap<>();
            interrupt.put("type", "__interaction__");
            interrupt.put("message", "确认范围？");
            interrupt.put("context", Map.of("options", List.of("A", "B")));
            push(translator.onChunk(new QueryChunk(QueryChunk.TYPE_INTERRUPT, interrupt)), execution);
            push(translator.onStreamClosed(), execution);
        }

        private static void runContinuation(DaTaskExecution execution) {
            DaEventTranslator translator = execution.translator();
            push(translator.onChunk(chunk("llm_output", 0, Map.of("content", "续跑正文"))), execution);
            push(translator.onChunk(chunk("answer", 0, Map.of("output", "续跑完成"))), execution);
            push(translator.onStreamClosed(), execution);
        }

        private static String inputOf(ServeRequest request) {
            // 引擎会在用户消息末尾附会话信息，只取原始输入部分
            return String.valueOf(request.getMessages().get(0).get("content")).split("\n\n\\[会话信息")[0];
        }

        private static QueryChunk chunk(String type, int index, Object payload) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("type", type);
            data.put("index", index);
            data.put("payload", payload);
            return new QueryChunk(QueryChunk.TYPE_CHUNK, data);
        }

        private static Map<String, Object> toolPayload(String toolName, String result) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tool_name", toolName);
            payload.put("tool_args", Map.of("path", "/tmp/x"));
            if (result != null) {
                payload.put("tool_result", result);
            }
            return payload;
        }

        private static void push(List<DaEvent> events, DaTaskExecution execution) {
            for (DaEvent event : events) {
                execution.buffer().push(execution.taskId(), event.event(), event.data());
            }
        }

        private static void sleepQuietly(long millis) {
            try {
                TimeUnit.MILLISECONDS.sleep(millis);
            } catch (InterruptedException failure) {
                throw new IllegalStateException("script sleep interrupted", failure);
            }
        }
    }
}

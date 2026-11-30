/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.DeepAnalyzeApplication;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;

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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * DA 兼容端点 E2E：脚本化 chunk 源驱动，验证线格式、心跳、关流、
 * 断线重连续传无缺口、reconnect_done 与错误表面。
 *
 * <p>本类以宽松属主模式（require-session-binding=false，显式降级）运行：
 * 覆盖不携带 sessionId 的 DA 纯转发重连路径与携带错误/正确 sessionId 的校验路径；
 * 强制模式（安全默认 true）由 DaCompatSessionBindingE2ETest 覆盖。</p>
 *
 * @since 0.1.1
 */
@SpringBootTest(classes = {DeepAnalyzeApplication.class, DaCompatControllerE2ETest.ScriptedExecutorConfig.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"deepanalyze.model.backend.client_provider=openai",
                "deepanalyze.model.backend.api_key=e2e-test-key",
                "deepanalyze.model.backend.base_url=http://127.0.0.1:9",
                "openjiuwen.service.middleware.checkpointer.type=in_memory",
                "openjiuwen.service.external.sandbox.enabled=false",
                "openjiuwen.service.middleware.skillhub.runtime-access.enabled=false",
                "deepanalyze.compat.heartbeat-ms=150",
                "deepanalyze.compat.require-session-binding=false"})
class DaCompatControllerE2ETest {
    /** 门闩注册表：gated 脚本等待测试放行（模拟执行中途）。 */
    static final CountDownLatch GATE = new CountDownLatch(1);

    private static final Duration READ_TIMEOUT = Duration.ofSeconds(15);

    @LocalServerPort
    private int port;

    @Test
    void runStream_happyPath_daFramesHeartbeatAndCloseOnDone() throws Exception {
        // Given / When
        List<SseFrame> raw = readSseUntilTerminal(postRunStream("happy"));
        List<SseFrame> frames = raw.stream().filter(frame -> !frame.isHeartbeat()).toList();
        // Then：start 为首帧且 id 为 {taskId}-1
        assertThat(frames.get(0).event).isEqualTo("start");
        String taskId = frames.get(0).id.substring(0, frames.get(0).id.lastIndexOf('-'));
        assertThat(frames.get(0).id).isEqualTo(taskId + "-1");
        // Then：思考增量/工具执行/轮次用量/轮次边界/终态事件齐备且按序
        List<String> eventNames = frames.stream().map(frame -> frame.event).toList();
        assertThat(eventNames).containsSubsequence("thinking_start", "thinking_delta", "content_start",
                "content_delta", "tool_call", "tool_result", "turn_usage", "turn", "complete", "done");
        // Then：id 序号连续无缺口（1..N）
        for (int index = 0; index < frames.size(); index++) {
            assertThat(frames.get(index).id).isEqualTo(taskId + "-" + (index + 1));
        }
        // Then：done 数据为单行 JSON 且 status=completed
        SseFrame done = frames.get(frames.size() - 1);
        assertThat(done.event).isEqualTo("done");
        assertThat(done.data).contains("\"status\":\"completed\"").doesNotContain("\n");
        // Then：心跳在场（脚本首 chunk 前停顿 400ms，心跳 150ms）
        assertThat(raw).anyMatch(SseFrame::isHeartbeat);
    }

    @Test
    void runStream_validationFailures_return400WithDaErrorBody() throws Exception {
        // Given / When：缺 sessionId
        HttpResponse<String> noSession = postJson("{\"input\":\"hi\"}");
        // Then
        assertThat(noSession.statusCode()).isEqualTo(400);
        assertThat(noSession.body()).contains("sessionId and input (or mediaIds) are required");
        // When：input 与 mediaIds 均空
        HttpResponse<String> noInput = postJson("{\"sessionId\":\"s1\"}");
        // Then
        assertThat(noInput.statusCode()).isEqualTo(400);
    }

    @Test
    void reconnect_afterDisconnect_replaysMissedEventsWithoutGap() throws Exception {
        // Given：连接 A 读 3 帧（start/thinking_start/thinking_delta）后断开
        InputStream streamA = postRunStream("gated");
        List<SseFrame> firstRead = readFrames(streamA, 3);
        String lastEventId = firstRead.get(2).id;
        String taskId = lastEventId.substring(0, lastEventId.lastIndexOf('-'));
        streamA.close();
        // When：放行脚本，任务跑完
        GATE.countDown();
        Thread.sleep(2000L);
        // When：连接 B 带 Last-Event-ID 重连
        List<SseFrame> all = readSseUntilTerminal(getStream(taskId, lastEventId));
        List<SseFrame> replayed = all.stream()
                .filter(frame -> !frame.isHeartbeat() && !"reconnect_done".equals(frame.event)).toList();
        // Then：重放从断点下一帧开始、seq 连续到 done、无缺口
        assertThat(replayed).isNotEmpty();
        assertThat(replayed.get(0).id).isEqualTo(taskId + "-4");
        for (int index = 0; index < replayed.size(); index++) {
            assertThat(replayed.get(index).id).isEqualTo(taskId + "-" + (index + 4));
        }
        assertThat(replayed.get(replayed.size() - 1).event).isEqualTo("done");
        // Then：已完成任务重放后补 reconnect_done 收尾
        assertThat(all.get(all.size() - 1).event).isEqualTo("reconnect_done");
    }

    @Test
    void reconnect_completedTask_replaysAndSendsReconnectDone() throws Exception {
        // Given：任务跑完（happy 脚本读到底即完成）
        List<SseFrame> frames = readSseUntilTerminal(postRunStream("happy"));
        String taskId = frames.get(0).id.substring(0, frames.get(0).id.lastIndexOf('-'));
        Thread.sleep(500L);
        // When：重连已完成任务
        List<SseFrame> replayed = readSseUntilTerminal(getStream(taskId, null)).stream()
                .filter(frame -> !frame.isHeartbeat()).toList();
        // Then：全量重放（含 start 与 done）后以 reconnect_done 收尾
        assertThat(replayed.get(0).event).isEqualTo("start");
        List<String> names = replayed.stream().map(frame -> frame.event).toList();
        assertThat(names).contains("done");
        assertThat(names.get(names.size() - 1)).isEqualTo("reconnect_done");
    }

    @Test
    void reconnect_unknownTask_returns404() throws Exception {
        // Given / When
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/agents/stream/no-such-task"))
                .timeout(READ_TIMEOUT).GET().build();
        HttpResponse<String> response =
                client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        // Then
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).contains("Task not found or buffer expired");
    }

    @Test
    void reconnect_wrongSessionId_returns404SameBody() throws Exception {
        // Given：任务跑完（属主 sessionId=sess-happy）
        List<SseFrame> frames = readSseUntilTerminal(postRunStream("happy"));
        String taskId = frames.get(0).id.substring(0, frames.get(0).id.lastIndexOf('-'));
        // When：以错误 sessionId 重放
        HttpResponse<String> wrong = getStreamWithSession(taskId, "sess-other");
        // Then：404 通用错误体（不区分不存在与无权访问）
        assertThat(wrong.statusCode()).isEqualTo(404);
        assertThat(wrong.body()).contains("Task not found or buffer expired");
        // When：以正确 sessionId 重放
        HttpResponse<InputStream> right = getStreamRaw(taskId, "sess-happy");
        // Then：放行
        assertThat(right.statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> getStreamWithSession(String taskId, String sessionId) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/agents/stream/" + taskId))
                .timeout(READ_TIMEOUT).header("X-Da-Session-Id", sessionId).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<InputStream> getStreamRaw(String taskId, String sessionId) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/agents/stream/" + taskId))
                .timeout(READ_TIMEOUT).header("X-Da-Session-Id", sessionId).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    private InputStream postRunStream(String script) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/agents/run-stream"))
                .timeout(READ_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"sessionId\":\"sess-" + script + "\",\"input\":\"script:" + script + "\"}"))
                .build();
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    private InputStream getStream(String taskId, String lastEventId) throws Exception {
        String query = lastEventId == null ? "" : "?lastEventId=" + lastEventId;
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/agents/stream/" + taskId + query))
                .timeout(READ_TIMEOUT).GET().build();
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    private HttpResponse<String> postJson(String json) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/agents/run-stream"))
                .timeout(READ_TIMEOUT).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private List<SseFrame> readSseUntilTerminal(InputStream stream) throws Exception {
        List<SseFrame> frames = new ArrayList<>();
        long deadline = System.nanoTime() + READ_TIMEOUT.toNanos();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            SseFrame current = new SseFrame();
            String line;
            while ((line = reader.readLine()) != null) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("sse read timed out, frames so far: " + frames.size());
                }
                if (line.isEmpty()) {
                    if (current.hasContent()) {
                        frames.add(current);
                    }
                    if ("reconnect_done".equals(current.event)) {
                        break;
                    }
                    current = new SseFrame();
                    continue;
                }
                current.consume(line);
            }
        }
        return frames;
    }

    private List<SseFrame> readFrames(InputStream stream, int count) throws Exception {
        List<SseFrame> frames = new ArrayList<>();
        // try-with-resources 关闭即断连（模拟客户端中途断开）
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            SseFrame current = new SseFrame();
            String line;
            while (frames.size() < count && (line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    if (current.hasContent()) {
                        frames.add(current);
                    }
                    current = new SseFrame();
                    continue;
                }
                current.consume(line);
            }
        }
        return frames;
    }

    /** SSE 帧解析（id/event/data 三字段 + 心跳注释行）。 */
    private static final class SseFrame {
        private String id = "";
        private String event = "";
        private String data = "";
        private boolean isHeartbeat;
        private int ignoredLineCount;

        void consume(String line) {
            if (line.startsWith("id: ")) {
                id = line.substring(4);
            } else if (line.startsWith("event: ")) {
                event = line.substring(7);
            } else if (line.startsWith("data: ")) {
                data = data.isEmpty() ? line.substring(6) : data + "\n" + line.substring(6);
            } else if (line.startsWith(": ")) {
                isHeartbeat = true;
            } else {
                ignoredLineCount++;
            }
        }

        boolean isHeartbeat() {
            return isHeartbeat;
        }

        boolean hasContent() {
            return !id.isEmpty() || !event.isEmpty() || !data.isEmpty() || isHeartbeat;
        }
    }

    /** 脚本化执行器：按 input 中的 script 名驱动翻译泵，替代真实模型链路。 */
    @TestConfiguration
    static class ScriptedExecutorConfig {
        @Bean
        DaTaskExecutor scriptedDaTaskExecutor() {
            return (DaTaskExecution execution) -> {
                String script = scriptOf(execution.request());
                if ("gated".equals(script)) {
                    runGated(execution);
                } else {
                    runHappy(execution);
                }
                DaHandlerTaskExecutor.settle(execution);
            };
        }

        private String scriptOf(ServeRequest request) {
            Object content = request.getMessages().get(0).get("content");
            // 引擎会在用户消息末尾附会话信息，脚本名只取原始输入部分
            return String.valueOf(content).split("\n\n\\[会话信息")[0].replace("script:", "");
        }

        private void runHappy(DaTaskExecution execution) {
            sleep(400L);
            DaEventTranslator translator = execution.translator();
            push(translator.onChunk(chunk("llm_reasoning", 0, Map.of("content", "先思考"))), execution);
            push(translator.onChunk(chunk("llm_output", 0, Map.of("content", "正文一"))), execution);
            push(translator.onChunk(chunk("tool_call", 0, toolPayload("read_file", null))), execution);
            push(translator.onChunk(chunk("tool_result", 0, toolPayload("read_file", "文件内容"))), execution);
            push(translator.onChunk(chunk("llm_usage", 0,
                    Map.of("usage_metadata", Map.of("input_tokens", 10, "output_tokens", 5)))), execution);
            push(translator.onChunk(chunk("llm_output", 1, Map.of("content", "正文二"))), execution);
            push(translator.onChunk(chunk("answer", 1, Map.of("output", "最终答案"))), execution);
            push(translator.onStreamClosed(), execution);
        }

        private void runGated(DaTaskExecution execution) {
            DaEventTranslator translator = execution.translator();
            push(translator.onChunk(chunk("llm_reasoning", 0, Map.of("content", "思考片段"))), execution);
            try {
                if (!GATE.await(10L, TimeUnit.SECONDS)) {
                    push(translator.onStreamError(new IllegalStateException("gate timeout")), execution);
                    return;
                }
            } catch (InterruptedException failure) {
                push(translator.onStreamError(failure), execution);
                return;
            }
            push(translator.onChunk(chunk("llm_output", 0, Map.of("content", "断点后的正文"))), execution);
            push(translator.onChunk(chunk("answer", 0, Map.of("output", "完成"))), execution);
            push(translator.onStreamClosed(), execution);
        }

        private void push(List<DaEvent> events, DaTaskExecution execution) {
            for (DaEvent event : events) {
                execution.buffer().push(execution.taskId(), event.event(), event.data());
            }
        }

        private QueryChunk chunk(String type, int index, Object payload) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("type", type);
            data.put("index", index);
            data.put("payload", payload);
            return new QueryChunk(QueryChunk.TYPE_CHUNK, data);
        }

        private Map<String, Object> toolPayload(String toolName, String result) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tool_name", toolName);
            payload.put("tool_args", Map.of("path", "/tmp/x"));
            if (result != null) {
                payload.put("tool_result", result);
            }
            return payload;
        }

        private void sleep(long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException failure) {
                throw new IllegalStateException("script sleep interrupted", failure);
            }
        }
    }
}

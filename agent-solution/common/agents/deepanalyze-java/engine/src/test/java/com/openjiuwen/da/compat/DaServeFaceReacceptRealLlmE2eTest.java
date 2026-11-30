/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.DeepAnalyzeApplication;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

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
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A2A 编排面（POST /v1/query，走 prepareTask 生命周期）的真 LLM e2e——锁「同会话顺序双问、
 * 两问均真实完成」的面契约：managed 生命周期内 agent 跨调用保持（interrupt/resume 协议），
 * 两问各自产出终态答案且均不得 busy；第二问在释放窗过后发出。
 *
 * <p>判据形态：断言两问的 SSE 流均出现终态答案帧
 * （{@code "type":"answer"} 且 {@code result_type} 为 answer、非 error）——任意 data 帧
 * 或仅无 busy 不足以证明成功（鉴权失败/采样 400 同样出 data 帧）。</p>
 *
 * <p>边界如实声明：关流先于释放——observer.onComplete 调 emitter.complete()（runtime 0.1.4
 * {@code QueryMvcController$1} 字节码）发生在 handler.streamQuery 内，编排器的 completeTask
 * 在其返回后才释放槽位，实测窗 0.2~3s；runtime 侧需让释放先于最终 done 下发，
 * 以消除该窗口。busy 在本面对客户端不可见且不关流（编排器把 prepareTask
 * 异常清理后原样重抛、不写 observer、emitter 不完成）：落窗即无限挂——{@code HttpRequest.timeout}
 * 只约束响应头到达、不约束 body 读取（本机探针实证），故读流另加
 * {@value #STREAM_READ_DEADLINE_SECONDS}s 硬边界把挂起转为带诊断的失败而非 CI 卡死。本测试不做
 * 即时性声称：第一问关流后显式等待 {@value #RELEASE_WINDOW_SETTLE_MILLIS} ms（> 窗上界）再发
 * 第二问；不设重试环——失败尝试自身也有释放窗，短退避重试会再次落窗。</p>
 *
 * <p>请求形态（runtime 反编译＋不可达端点探针双侦察实证）：body 为
 * {@code {"conversation_id": "...", "messages": [{"role": "user", "content": "..."}], "stream": true}}
 * （顶字段 {@code query} 不被入参层拾取；messages 形态过输入校验并抵达模型调用）。</p>
 *
 * <p>Env（类级 @EnabledIf，先于 Spring 上下文）：OPENJIUWEN_API_KEY／OPENJIUWEN_BASE_URL／
 * OPENJIUWEN_MODEL。</p>
 *
 * @since 0.1.4
 */
@SpringBootTest(classes = DeepAnalyzeApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"deepanalyze.model.backend.client_provider=openai",
                "deepanalyze.model.backend.api_key=${OPENJIUWEN_API_KEY:}",
                "deepanalyze.model.backend.base_url=${OPENJIUWEN_BASE_URL:}",
                "deepanalyze.model.model.model=${OPENJIUWEN_MODEL:glm-5.3-flash}",
                "openjiuwen.service.middleware.checkpointer.type=in_memory",
                "openjiuwen.service.external.sandbox.enabled=false",
                "openjiuwen.service.middleware.skillhub.runtime-access.enabled=false",
                "deepanalyze.compat.require-session-binding=false"})
@org.junit.jupiter.api.condition.EnabledIf(
        "com.openjiuwen.da.compat.DaServeFaceReacceptRealLlmE2eTest#envReady")
class DaServeFaceReacceptRealLlmE2eTest {
    private static final String API_KEY = System.getenv("OPENJIUWEN_API_KEY");
    private static final String BASE_URL = System.getenv("OPENJIUWEN_BASE_URL");
    private static final String MODEL = System.getenv("OPENJIUWEN_MODEL");
    private static final long RELEASE_WINDOW_SETTLE_MILLIS = 5_000L;
    private static final long STREAM_READ_DEADLINE_SECONDS = 240L;

    @LocalServerPort
    private int port;

    /**
     * 类级门控（先于 Spring 上下文构建）。
     *
     * @return 三环境变量齐备为 true
     */
    static boolean envReady() {
        return API_KEY != null && !API_KEY.isBlank() && BASE_URL != null && !BASE_URL.isBlank()
                && MODEL != null && !MODEL.isBlank();
    }

    /**
     * A2A 面顺序双问：两问均在同一 conversation 下真实完成（终态答案帧、非 error）且均不得
     * busy；第二问在第一问关流并等过释放窗后发出。
     *
     * @throws Exception 模型调用或断言失败
     */
    @Test
    void a2aFace_sequentialQueries_bothCompleteWithTerminalAnswer() throws Exception {
        String conversationId = "e2e-serve-seq-" + System.currentTimeMillis();

        List<String> firstEvents = queryWithinDeadline(conversationId, "用一句话回答：1+1 等于几？", "第一问");
        assertTerminalAnswer(firstEvents, "第一问");
        assertNoBusy(firstEvents, "第一问（无在飞任务）");

        // 关流（observer.onComplete→emitter.complete）先于编排器 completeTask，实测窗 0.2~3s；
        // busy 在本面不可见且不关流，落窗即挂——不锁即时性，等窗过再发第二问
        Thread.sleep(RELEASE_WINDOW_SETTLE_MILLIS);

        List<String> secondEvents = queryWithinDeadline(conversationId, "用一句话回答：2+2 等于几？", "第二问");
        assertTerminalAnswer(secondEvents, "第二问");
        assertNoBusy(secondEvents, "第二问（释放窗过后）");
    }

    private static void assertTerminalAnswer(List<String> events, String label) {
        // 判据实现在 SseTerminalAnswer（独立成类不受本类 env 门控影响，帧形态由其单测直锁）
        assertThat(SseTerminalAnswer.hasTerminalAnswer(events))
                .as(label + "须产出终态答案帧（type=answer 且 result_type=answer）").isTrue();
    }

    private static void assertNoBusy(List<String> events, String label) {
        assertThat(isBusy(events)).as(label + "：不得被 busy 拒绝").isFalse();
    }

    private static boolean isBusy(List<String> events) {
        // 本面（A2A 编排器）busy 不写流，此判定为防御性死码；保留给会写 error chunk 的
        // DefaultServeOrchestrator 形态——届时 busy 文本可见、此断言生效
        return String.join("\n", events).toLowerCase().contains("conversation busy");
    }

    /**
     * 带读流硬边界的 /v1/query：{@code HttpRequest.timeout} 只约束响应头到达、不约束 body 读取——
     * 本面 busy 时头即达、流永不关，readLine 会无限阻塞；以 Future.get 到期把挂起转为带诊断的失败。
     * 到期后读线程仍阻塞于连接上，随测试 JVM 结束回收。
     *
     * @param conversationId 会话 id
     * @param question 问题文本
     * @param label 诊断标签
     * @return 收到的原始 SSE 行
     * @throws Exception IO 或模型调用失败
     */
    private List<String> queryWithinDeadline(String conversationId, String question, String label)
            throws Exception {
        ExecutorService reader = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            return reader.submit(() -> queryUntilClosed(conversationId, question))
                    .get(STREAM_READ_DEADLINE_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException hung) {
            throw new AssertionError(label + "：SSE 流 " + STREAM_READ_DEADLINE_SECONDS
                    + "s 内未关流——本面 busy 不可见且不关流，疑落释放窗或槽位未释放", hung);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw failure;
        } finally {
            reader.shutdownNow();
        }
    }

    /**
     * 发起一次 /v1/query 并消费 SSE 流至关流（EOF）。本面不产 {@code event: done}／
     * {@code "status":"done"} 帧；关流由 observer.onComplete 内的 emitter.complete() 触发，
     * 它先于编排器的 completeTask——EOF 不代表槽位已释放。请求级 timeout 只管响应头，读流
     * 硬边界由 {@link #queryWithinDeadline} 施加。
     *
     * @param conversationId 会话 id
     * @param question 问题文本
     * @return 收到的原始 SSE 行
     * @throws Exception IO 或模型调用失败
     */
    private List<String> queryUntilClosed(String conversationId, String question) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/v1/query"))
                .timeout(Duration.ofSeconds(240))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"conversation_id\":\"" + conversationId
                        + "\",\"messages\":[{\"role\":\"user\",\"content\":\"" + question
                        + "\"}],\"stream\":true}"))
                .build();
        List<String> lines = new ArrayList<>();
        // 不显式关闭 HttpClient：本工程编译目标 --release 17，该接口的 AutoCloseable/close
        // 是 JDK 21 才进入 API 的——编译层不可见；两问各建一个 client，随测试 JVM 退出回收
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        try (InputStream stream = client.send(request, HttpResponse.BodyHandlers.ofInputStream()).body();
                BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
            }
        }
        return lines;
    }
}

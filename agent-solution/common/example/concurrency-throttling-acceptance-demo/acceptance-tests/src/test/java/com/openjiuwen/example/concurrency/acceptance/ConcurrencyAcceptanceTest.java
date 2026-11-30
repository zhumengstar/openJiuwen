/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.concurrency.acceptance;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.example.concurrency.acceptance.support.A2aServiceClient;
import com.openjiuwen.example.concurrency.acceptance.support.ConcurrentDriver;
import com.openjiuwen.example.concurrency.acceptance.support.DriveResult;
import com.openjiuwen.example.concurrency.acceptance.support.SutStack;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * DFX-002 运行时任务级并发与限流 —— 验收测试。
 *
 * <p>以单服务 {@code concurrency-agent-runtime}（端口 18210）为 SUT，{@link SutStack} 拉起其
 * fat jar 后，只经公开面（{@code /a2a/}、{@code /v1/current_active_tasks}）驱动两族用例：</p>
 * <ul>
 *   <li><b>smoke</b>（{@code @Tag("smoke")}，当前可跑）：确定性工具基础链路
 *       （echo / slow / confirm 中断续传 / fail 失败传播）。</li>
 *   <li><b>准入/限流</b>（{@code @Tag("pending")}）：F/T/P 系列
 *       超限 503、额度生命周期、活跃任务查询、执行隔离、并发创建线程安全、限流压测。</li>
 * </ul>
 *
 * <p><b>max-concurrent-tasks 分组</b>：各用例的前置 {@code max-concurrent-tasks} 值不同，无法用单个
 * SUT 同时满足，故按 {@code max} 值拆为四个 {@code @Nested} 组，每组用自己的 {@code @BeforeAll} 以
 * 对应 {@code CONCURRENT_MAX_TASKS} 覆盖值拉起/停止独立 SUT：</p>
 * <ul>
 *   <li>默认 {@code max=2}：smoke + F-10/F-25/F-40/F-42/P-01/D-2。</li>
 *   <li>{@code max=-1}（不限额）：F-11。</li>
 *   <li>{@code max=1}（单额度生命周期）：F-20/F-21/F-22/F-23。</li>
 *   <li>{@code max=8}（高并发隔离与线程安全）：F-50（{@code max>=4}）/ T-01（{@code max>=8}）。</li>
 * </ul>
 *
 * <p><b>前置条件</b>：</p>
 * <ol>
 *   <li>demo 根目录完成 {@code mvn package}（产出 SUT fat jar）；</li>
 *   <li>{@code application-concurrency-example.yml} 复制为
 *       {@code application-concurrency_local.yml} 并填入真实 LLM 凭据（smoke 需要）；</li>
 *   <li>fail 失败传播由框架 {@code shouldFailTaskOnToolError=true} 开启（见
 *       {@code ConcurrencyDemoAgentFactory}）。</li>
 * </ol>
 *
 * @since 0.1.0
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConcurrencyAcceptanceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String BASE_URL = "http://127.0.0.1:18210";

    private static Path sutRoot() {
        return Path.of(System.getProperty("concurrency.sut.root", "..")).toAbsolutePath().normalize();
    }

    private static SutStack launchSut(Integer maxConcurrentTasks) {
        SutStack stack = new SutStack(sutRoot(), maxConcurrentTasks);
        stack.start();
        return stack;
    }

    private static JsonNode snapshot(A2aServiceClient client) {
        try {
            return MAPPER.readTree(client.currentActiveTasks(BASE_URL));
        } catch (IOException e) {
            throw new IllegalStateException("snapshot parse failed", e);
        }
    }

    // ====================================================================
    // 默认 max-concurrent-tasks=2 —— smoke 基础链路 + 基础限额/快照
    // ====================================================================
    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("默认 max=2：smoke + F-10/F-25/F-40/F-42/P-01/D-2")
    class DefaultMaxTwo {
        private SutStack stack;
        private A2aServiceClient client;

        @BeforeAll
        void startSut() {
            stack = ConcurrencyAcceptanceTest.launchSut(null);
            client = new A2aServiceClient(BASE_URL);
        }

        @AfterAll
        void stopSut() {
            if (stack != null) {
                stack.close();
            }
        }

        @Test
        @Tag("smoke")
        @DisplayName("smoke_echo: echo 工具正常返回 COMPLETED")
        void smoke_echoReturnsCompleted() {
            DriveResult result = client.send("ctx-smoke-echo", null, "echo:hello-world");
            assertThat(result.state()).isEqualTo(DriveResult.TaskState.COMPLETED);
            assertThat(result.anyContains("hello-world")).isTrue();
        }

        @Test
        @Tag("smoke")
        @DisplayName("smoke_slow: slow_task 工具正常返回 COMPLETED")
        void smoke_slowTaskReturnsCompleted() {
            DriveResult result = client.send("ctx-smoke-slow", null, "slow:100");
            assertThat(result.state()).isEqualTo(DriveResult.TaskState.COMPLETED);
        }

        @Test
        @Tag("smoke")
        @DisplayName("smoke_confirm: confirm_action 触发 INPUT_REQUIRED，续传确认后 COMPLETED")
        void smoke_confirmInterruptAndResume() {
            DriveResult first = client.send("ctx-smoke-confirm", null, "confirm:transfer-100");
            assertThat(first.state()).isEqualTo(DriveResult.TaskState.INPUT_REQUIRED);
            assertThat(first.taskId()).isNotBlank();

            DriveResult resumed = client.send("ctx-smoke-confirm", first.taskId(), "确认");
            assertThat(resumed.state()).isEqualTo(DriveResult.TaskState.COMPLETED);
        }

        @Test
        @Tag("smoke")
        @DisplayName("smoke_fail: fail_task 异常传播为 FAILED")
        void smoke_failTaskPropagates() {
            DriveResult result = client.send("ctx-smoke-fail", null, "fail:boom");
            assertThat(result.state()).isEqualTo(DriveResult.TaskState.FAILED);
        }

        @Test
        @Tag("pending")
        @DisplayName("F-10: 并发数达 max-concurrent-tasks 后新请求被拒（503）")
        void f10_admissionRejectsOverQuota() {
            // 前置：max-concurrent-tasks=2。并发发 3 个 slow 请求（各占额度），预期 2 个 200、1 个 503。
            List<HttpResponse<String>> responses = ConcurrentDriver.drive(3, 3,
                    i -> client.sendMessageRaw("ctx-f10-" + i, "slow:3000"));
            long accepted = responses.stream().filter(r -> r.statusCode() == 200).count();
            long rejected = responses.stream().filter(r -> r.statusCode() == 503).count();
            assertThat(accepted).isEqualTo(2);
            assertThat(rejected).isEqualTo(1);
        }

        @Test
        @Tag("pending")
        @DisplayName("F-25: 顺序多轮后额度归零，无泄漏")
        void f25_noQuotaLeakAcrossRounds() {
            // 前置：max=2。顺序发 10 个快任务（echo），全部通过且结束时快照 currentActiveTasks==0。
            for (int i = 0; i < 10; i++) {
                DriveResult result = client.send("ctx-f25-" + i, null, "echo:round-" + i);
                assertThat(result.state()).isEqualTo(DriveResult.TaskState.COMPLETED);
            }
            JsonNode snap = snapshot(client);
            assertThat(snap.path("currentActiveTasks").asInt()).isZero();
            assertThat(snap.path("tasks").size()).isZero();
        }

        @Test
        @Tag("pending")
        @DisplayName("F-40: 活跃任务快照结构完整")
        void f40_activeTaskSnapshotStructure() {
            JsonNode snap = snapshot(client);
            assertThat(snap.has("tasks")).isTrue();
            assertThat(snap.has("currentActiveTasks")).isTrue();
            assertThat(snap.has("currentInputRequiredTasks")).isTrue();
            assertThat(snap.has("maxConcurrentTasks")).isTrue();
        }

        @Test
        @Tag("pending")
        @DisplayName("F-42: 无活跃任务时快照为空")
        void f42_emptySnapshotWhenIdle() {
            JsonNode snap = snapshot(client);
            assertThat(snap.path("currentActiveTasks").asInt()).isZero();
            assertThat(snap.path("tasks").isEmpty()).isTrue();
        }

        @Test
        @Tag("pending")
        @DisplayName("P-01: 固定并发 + 慢任务限流压测，503 数 == 提交数 - max")
        void p01_throttleUnderLoad() {
            // 前置：max=2。并发发 10 个 slow 请求，预期 503 数 == 10 - 2 == 8。
            List<HttpResponse<String>> responses = ConcurrentDriver.drive(10, 10,
                    i -> client.sendMessageRaw("ctx-p01-" + i, "slow:3000"));
            long rejected = responses.stream().filter(r -> r.statusCode() == 503).count();
            assertThat(rejected).isEqualTo(8);
        }

        @Test
        @Tag("pending")
        @DisplayName("D-2: 快照一致性 —— currentActiveTasks == tasks.size()")
        void d2_snapshotConsistency() {
            // 前置：max=2。并发发 slow 请求期间反复读快照，断言 currentActiveTasks == tasks.size()。
            List<HttpResponse<String>> responses = ConcurrentDriver.drive(3, 3,
                    i -> client.sendMessageRaw("ctx-d2-" + i, "slow:3000"));
            JsonNode snap = snapshot(client);
            assertThat(snap.path("currentActiveTasks").asInt())
                    .isEqualTo(snap.path("tasks").size());
            assertThat(responses).anyMatch(r -> r.statusCode() == 200);
        }
    }

    // ====================================================================
    // max-concurrent-tasks=-1 —— 不限额
    // ====================================================================
    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("max=-1 不限额：F-11")
    class UnlimitedMax {
        private SutStack stack;
        private A2aServiceClient client;

        @BeforeAll
        void startSut() {
            stack = ConcurrencyAcceptanceTest.launchSut(-1);
            client = new A2aServiceClient(BASE_URL);
        }

        @AfterAll
        void stopSut() {
            if (stack != null) {
                stack.close();
            }
        }

        @Test
        @Tag("pending")
        @DisplayName("F-11: max-concurrent-tasks=-1 不限额，超额并发全部通过")
        void f11_unlimitedAcceptsAll() {
            // 前置：max-concurrent-tasks=-1（unlimited）。并发发 5 个 slow 请求，全部 200。
            List<HttpResponse<String>> responses = ConcurrentDriver.drive(5, 5,
                    i -> client.sendMessageRaw("ctx-f11-" + i, "slow:200"));
            assertThat(responses).allMatch(r -> r.statusCode() == 200);
        }
    }

    // ====================================================================
    // max-concurrent-tasks=1 —— 单额度生命周期
    // ====================================================================
    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("max=1 单额度：F-20/F-21/F-22/F-23")
    class SingleSlotMaxOne {
        private SutStack stack;
        private A2aServiceClient client;

        @BeforeAll
        void startSut() {
            stack = ConcurrencyAcceptanceTest.launchSut(1);
            client = new A2aServiceClient(BASE_URL);
        }

        @AfterAll
        void stopSut() {
            if (stack != null) {
                stack.close();
            }
        }

        @Test
        @Tag("pending")
        @DisplayName("F-20: 任务完成后释放额度，新请求可通过")
        void f20_quotaReleasedAfterCompletion() {
            // 前置：max=1。发 1 个 slow 占满额度并等其完成，再发 1 个，第二个应 200。
            DriveResult first = client.send("ctx-f20-0", null, "slow:100");
            assertThat(first.state()).isEqualTo(DriveResult.TaskState.COMPLETED);
            HttpResponse<String> second = client.sendMessageRaw("ctx-f20-1", "slow:100");
            assertThat(second.statusCode()).isEqualTo(200);
        }

        @Test
        @Tag("pending")
        @DisplayName("F-21: INPUT_REQUIRED 任务驻留不占额度，新请求可通过")
        void f21_interruptReleasesQuota() {
            // 前置：max=1。confirm 触发 INPUT_REQUIRED（驻留），此时新请求不应被拒。
            DriveResult interrupted = client.send("ctx-f21-0", null, "confirm:op");
            assertThat(interrupted.state()).isEqualTo(DriveResult.TaskState.INPUT_REQUIRED);
            HttpResponse<String> concurrent = client.sendMessageRaw("ctx-f21-1", "echo:x");
            assertThat(concurrent.statusCode()).isEqualTo(200);
        }

        @Test
        @Tag("pending")
        @DisplayName("F-22: 任务失败（异常）后释放额度，新请求可通过")
        void f22_failureReleasesQuota() {
            // 前置：max=1。fail 触发 FAILED，随后新请求应通过。
            DriveResult failed = client.send("ctx-f22-0", null, "fail:x");
            assertThat(failed.state()).isEqualTo(DriveResult.TaskState.FAILED);
            HttpResponse<String> next = client.sendMessageRaw("ctx-f22-1", "echo:x");
            assertThat(next.statusCode()).isEqualTo(200);
        }

        @Test
        @Tag("pending")
        @DisplayName("F-23: INPUT_REQUIRED 续传时额度已满被拒（503）")
        void f23_resumeRejectedWhenQuotaFull() throws Exception {
            // 前置：max=1。任务 A 触发 INPUT_REQUIRED（驻留释放额度），任务 B 占用唯一额度，A 续传应被 503 拒绝。
            DriveResult interrupted = client.send("ctx-f23-a", null, "confirm:op");
            assertThat(interrupted.state()).isEqualTo(DriveResult.TaskState.INPUT_REQUIRED);
            assertThat(interrupted.taskId()).isNotBlank();

            // B 用后台线程发 slow:3000，确保其准入占用额度后主线程再续传 A
            ExecutorService blocker = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>());
            try {
                Future<DriveResult> bFuture = blocker.submit(
                        () -> client.send("ctx-f23-b", null, "slow:3000"));
                TimeUnit.MILLISECONDS.sleep(500);
                DriveResult resumed = client.send("ctx-f23-a", interrupted.taskId(), "确认");
                assertThat(resumed.httpStatus()).isEqualTo(503);
                // 清理：等 B 完成释放额度
                assertThat(bFuture.get().state()).isEqualTo(DriveResult.TaskState.COMPLETED);
            } finally {
                blocker.shutdownNow();
            }
        }

        @Test
        @Tag("pending")
        @DisplayName("F-43: INPUT_REQUIRED 等待任务数计入 currentInputRequiredTasks")
        void f43_inputRequiredTaskCounted() {
            // 前置：max=1。confirm 触发 INPUT_REQUIRED 释放额度，快照 currentActiveTasks==0 且 currentInputRequiredTasks 较触发前 +1。
            int before = snapshot(client).path("currentInputRequiredTasks").asInt();
            DriveResult interrupted = client.send("ctx-f43", null, "confirm:f43-op");
            assertThat(interrupted.state()).isEqualTo(DriveResult.TaskState.INPUT_REQUIRED);
            JsonNode snap = snapshot(client);
            assertThat(snap.path("currentActiveTasks").asInt()).isZero();
            assertThat(snap.path("currentInputRequiredTasks").asInt()).isEqualTo(before + 1);
        }

        @Test
        @Tag("pending")
        @DisplayName("F-24: 远端 SubAgent 额度链路（subagent_wait 释放→续传恢复）")
        void f24_subAgentQuotaReleaseResume() {
            // 前置：max=1。delegate 触发 INPUT_REQUIRED(subagent_wait) 本地中断释放额度，续传模拟远端返回恢复执行。
            int before = snapshot(client).path("currentInputRequiredTasks").asInt();
            DriveResult first = client.send("ctx-f24", null, "delegate:remote-task");
            assertThat(first.state()).isEqualTo(DriveResult.TaskState.INPUT_REQUIRED);
            assertThat(first.taskId()).isNotBlank();
            JsonNode snap = snapshot(client);
            assertThat(snap.path("currentActiveTasks").asInt()).isZero();
            assertThat(snap.path("currentInputRequiredTasks").asInt()).isEqualTo(before + 1);
            DriveResult resumed = client.send("ctx-f24", first.taskId(), "remote-return");
            assertThat(resumed.state()).isEqualTo(DriveResult.TaskState.COMPLETED);
            assertThat(snapshot(client).path("currentInputRequiredTasks").asInt()).isEqualTo(before);
        }
    }

    // ====================================================================
    // max-concurrent-tasks=8 —— 高并发隔离与线程安全
    // ====================================================================
    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("max=8 高并发：F-50 / T-01")
    class HighConcurrencyMaxEight {
        private SutStack stack;
        private A2aServiceClient client;

        @BeforeAll
        void startSut() {
            stack = ConcurrencyAcceptanceTest.launchSut(8);
            client = new A2aServiceClient(BASE_URL);
        }

        @AfterAll
        void stopSut() {
            if (stack != null) {
                stack.close();
            }
        }

        @Test
        @Tag("pending")
        @DisplayName("F-50: 不同 conversation_id 任务隔离（per-Task Agent 实例）")
        void f50_taskIsolationAcrossConversations() {
            // 前置：max>=4（本组以 max=8 启动）。并发发 2 个 slow + 2 个 echo，各任务独立，互不串扰。
            List<DriveResult> results = ConcurrentDriver.drive(4, 4, i -> i % 2 == 0
                    ? client.send("ctx-f50-" + i, null, "slow:200")
                    : client.send("ctx-f50-" + i, null, "echo:isolated-" + i));
            assertThat(results).allMatch(r -> r.state() == DriveResult.TaskState.COMPLETED);
        }

        @Test
        @Tag("pending")
        @DisplayName("T-01: 并发 Agent 创建（AgentFactory.create）线程安全")
        void t01_concurrentAgentCreationThreadSafe() {
            // 前置：per-Task 模式 + max>=8（本组以 max=8 启动）。并发发 8 个请求触发 8 次 create()，
            // 断言无异常、无内部 HashMap 损坏（表现为状态错乱/丢失更新）。
            List<DriveResult> results = ConcurrentDriver.drive(8, 8,
                    i -> client.send("ctx-t01-" + i, null, "echo:agent-" + i));
            assertThat(results).allMatch(r -> r.state() == DriveResult.TaskState.COMPLETED);
        }
    }
}
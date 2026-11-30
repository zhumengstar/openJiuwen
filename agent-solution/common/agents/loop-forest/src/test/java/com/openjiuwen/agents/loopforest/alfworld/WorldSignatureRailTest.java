/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.alfworld;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * {@link WorldSignatureRail} 确定性单测（零 LLM/零环境——RevisitBench
 * 机制的 mutation-RED 靶）。
 *
 * <p>锁定行为：指纹身份稳健；决策锚执法（同（出发态，动作）重复拒+
 * 备忘，乒乓环第二圈即拦，新动作恒放行——拦重复不拦探索）；死胡同
 * 阈值标记进森林真源；逃生门 fail-open；指标从真源派生。
 *
 * @since 2026-09
 */
class WorldSignatureRailTest {
    private static final String INIT = "You are in the middle of a room.";

    private static AgentCallbackContext ctx(final ToolCallInputs inputs) {
        return AgentCallbackContext.builder()
                .agent(new Object()).inputs(inputs)
                .extra(new HashMap<>()).build();
    }

    private static ToolCallInputs act(final String action, final Object result) {
        ToolCallInputs fixtureTool = new ToolCallInputs();
        fixtureTool.setToolName("env_act");
        fixtureTool.setToolArgs(Map.of("action", action));
        fixtureTool.setToolResult(result);
        return fixtureTool;
    }

    private static void after(final WorldSignatureRail rail,
            final String action, final String obs) {
        rail.afterToolCall(ctx(act(action, Map.of("obs", obs))));
    }

    private static java.util.Optional<String> attempt(
            final WorldSignatureRail rail, final String action) {
        ToolCallInputs ti = act(action, null);
        rail.beforeToolCall(ctx(ti));
        if (ti.getToolResult() == null) {
            return java.util.Optional.<String>empty();
        }
        return java.util.Optional.ofNullable(
                String.valueOf(((Map<?, ?>) ti.getToolResult()).get("memo")));
    }

    @Test
    void fingerprintStableAndEpisodeScoped() {
        WorldSignatureRail a = new WorldSignatureRail("task-a");
        assertThat(a.fingerprintOf("You arrive at cabinet 1."))
                .isEqualTo(a.fingerprintOf("You arrive at cabinet 1."))
                .isNotEqualTo(a.fingerprintOf("You arrive at cabinet 2."));
        WorldSignatureRail b = new WorldSignatureRail("task-b");
        assertThat(b.fingerprintOf("You arrive at cabinet 1."))
                .as("同观测跨 episode 不同身份")
                .isNotEqualTo(a.fingerprintOf("You arrive at cabinet 1."));
    }

    @Test
    void sameStateSameActionRejectedWithMemo() {
        WorldSignatureRail rail = new WorldSignatureRail("t");
        rail.initialize(INIT);
        after(rail, "look", "Nothing happens.");
        // 从 N 态再次执行 look（决策锚：记在出发态 N 的审计链）
        after(rail, "look", "Nothing happens.");
        // 第三次尝试同（出发态，动作）→ 拒 + 备忘含历史结果
        var memo = attempt(rail, "look");
        assertThat(memo.get()).as("同（出发态，动作）重复被拒")
                .contains("「look」在此状态已执行过")
                .contains("Nothing happens.");
    }

    @Test
    void pingPongCycleCaughtInSecondRound() {
        WorldSignatureRail rail = new WorldSignatureRail("t");
        rail.initialize(INIT);
        after(rail, "go to cabinet 1", "You arrive at cabinet 1.");
        after(rail, "go to countertop 1", "You arrive at countertop 1.");
        after(rail, "go to cabinet 1", "You arrive at cabinet 1.");
        // 第二圈回到 cabinet 态：从这里执行过的 go to countertop 1
        // 已在出发态审计链上 → 拦截
        var memo = attempt(rail, "go to countertop 1");
        assertThat(memo.get()).as("乒乓环第二圈被决策锚拦截")
                .contains("go to countertop 1")
                .contains("You arrive at countertop 1.");
    }

    @Test
    void novelActionAlwaysPassesEvenInDeadendState() {
        WorldSignatureRail rail = new WorldSignatureRail("t");
        rail.initialize(INIT);
        for (int i = 0; i < WorldSignatureRail.DEADEND_ENTERINGS; i++) {
            after(rail, "look " + i, "Nothing happens.");
            after(rail, "pivot " + i, "elsewhere " + i + ".");
        }
        after(rail, "look back", "Nothing happens.");
        assertThat(rail.deadendFingerprints())
                .contains(rail.fingerprintOf("Nothing happens."));
        assertThat(attempt(rail, "use desklamp 1"))
                .as("死胡同态的新动作恒放行（拦重复不拦探索）").isEmpty();
    }

    @Test
    void deadendEnrichesRepeatMemoWithCategoryAdvice() {
        WorldSignatureRail rail = new WorldSignatureRail("t");
        rail.initialize(INIT);
        after(rail, "look", "Nothing happens.");
        after(rail, "look", "Nothing happens.");
        for (int i = 0; i < WorldSignatureRail.DEADEND_ENTERINGS; i++) {
            after(rail, "pivot " + i, "elsewhere " + i + ".");
            after(rail, "look", "Nothing happens.");
        }
        var memo = attempt(rail, "look");
        assertThat(memo.get()).contains("死胡同").contains("换方向");
    }

    @Test
    void escapeHatchAfterMaxRejections() {
        WorldSignatureRail rail = new WorldSignatureRail("t");
        rail.initialize(INIT);
        after(rail, "look", "Nothing happens.");
        after(rail, "look", "Nothing happens.");
        for (int i = 0; i < WorldSignatureRail.MAX_REJECTIONS; i++) {
            assertThat(attempt(rail, "look"))
                    .as("第 " + (i + 1) + " 次拒绝").isPresent();
        }
        assertThat(attempt(rail, "look"))
                .as("逃生门——超过 MAX_REJECTIONS 后放行（fail-open）").isEmpty();
    }

    @Test
    void forestIsSingleSourceOfTruth() {
        WorldSignatureRail rail = new WorldSignatureRail("t");
        rail.initialize(INIT);
        after(rail, "go to cabinet 1", "You arrive at cabinet 1.");
        after(rail, "go to drawer 1", "You arrive at drawer 1.");
        after(rail, "go to cabinet 1", "You arrive at cabinet 1.");
        after(rail, "go to drawer 1", "You arrive at drawer 1.");
        after(rail, "go to cabinet 1", "You arrive at cabinet 1.");

        var forest = rail.forest();
        String fpCabinet = rail.fingerprintOf("You arrive at cabinet 1.");
        assertThat(forest.deadendByFingerprint(fpCabinet))
                .as("死胡同标记在森林真源（pruneReason 可审计）").isPresent();
        assertThat(forest.signatureOf(forest.deadendByFingerprint(fpCabinet)
                .orElseThrow()).orElseThrow().pruneReason())
                .contains("重入 3 次");
        assertThat(forest.size())
                .as("分支数=到过的世界状态数（INIT+2 状态）").isEqualTo(3);
        // 动作审计链在分支 contributions 上
        assertThat(forest.signatureOf(forest.deadendByFingerprint(fpCabinet)
                .orElseThrow()).orElseThrow().contributions().stream()
                .anyMatch(c -> c.startsWith(WorldSignatureRail.ACT_PREFIX)))
                .as("动作尝试记在出发态审计链").isTrue();
    }

    @Test
    void enteringsMetricCountsReentry() {
        WorldSignatureRail rail = new WorldSignatureRail("t");
        rail.initialize(INIT);
        String obs = "You arrive at sinkbasin 1.";
        after(rail, "a1", obs);
        after(rail, "a2", "elsewhere.");
        after(rail, "a3", obs);
        after(rail, "a4", "another place.");
        after(rail, "a5", obs);
        assertThat(rail.enterings().get(rail.fingerprintOf(obs)))
                .as("重入计数=进入次数（原地踏步不重复计数）")
                .isEqualTo(3);
        assertThat(rail.enterings())
                .as("状态条目=INIT+三个观测态（sink/elsewhere/another）")
                .hasSize(4);
    }

    @Test
    void stationaryStepDoesNotCountAsReentry() {
        WorldSignatureRail rail = new WorldSignatureRail("t");
        rail.initialize(INIT);
        after(rail, "look", "Nothing happens.");
        after(rail, "look", "Nothing happens.");
        after(rail, "look", "Nothing happens.");
        assertThat(rail.enterings().get(rail.fingerprintOf("Nothing happens.")))
                .as("观测未变的连续动作=一次停留")
                .isEqualTo(1);
        assertThat(rail.deadendFingerprints())
                .as("停留不算重入 → 不误标死胡同").isEmpty();
    }

    @Test
    void stateQuotaExhaustsPerStateNotPerAction() {
        WorldSignatureRail rail = new WorldSignatureRail("t");
        rail.initialize(INIT);
        after(rail, "x1", INIT);
        after(rail, "x2", INIT);
        // x1 烧穿状态配额（v5.2 状态级：2 次后放行）
        assertThat(attempt(rail, "x1")).isPresent();
        assertThat(attempt(rail, "x1")).isPresent();
        assertThat(attempt(rail, "x1"))
                .as("状态配额烧穿后放行（fail-open）").isEmpty();
        // x2 是同状态的另一个重复——状态配额已烧穿，同样放行。
        // 这是 v5.2 有意接受的行为（v5.1 对级修复了此漏但 won -4.5pp
        // 实证代价过高——G(goal-in-obs) 的杠杆大于堵此漏）
        assertThat(attempt(rail, "x2"))
                .as("状态配额下同状态异动作同样放行（v5.2 已知接受）")
                .isEmpty();
    }

    @Test
    void rejectedAndErrorReceiptsDoNotPolluteWorldState() {
        WorldSignatureRail rail = new WorldSignatureRail("t");
        rail.initialize(INIT);
        after(rail, "look", "Nothing happens.");
        int before = rail.forest().size();
        // 模拟最坏分发序：veto 拒绝后 afterToolCall 仍被回调（回执=备忘 map）
        rail.afterToolCall(ctx(act("look",
                Map.of("rejected", true, "memo", "world-signature: ..."))));
        // 环境错误同理（桥故障不是世界观测）
        rail.afterToolCall(ctx(act("look",
                Map.of("error", "environment failed"))));
        assertThat(rail.forest().size())
                .as("拒绝/错误回执不入指纹域（世界状态身份不被污染）")
                .isEqualTo(before);
        assertThat(rail.enterings()).hasSize(2);
    }

    @Test
    void concurrentDispatchKeepsStateMachineAtomic() throws Exception {
        // B2 回归探针（4-lens 碰撞实证）：宿主单轮多 tool_calls 并行派发
        // （仓内实测 20-27% 回合可达）下，旧实现的 afterToolCall
        // check-then-act 可为同指纹双建分支、配额检查-自增可超上限——
        // 锁 + computeIfAbsent 后必须零异常、分支数确定、拒绝不超配额
        WorldSignatureRail rail = new WorldSignatureRail("t");
        rail.initialize(INIT);
        after(rail, "seed", "obs-seed");
        int iters = 200;
        java.util.List<Exception> errors =
                java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.List<String> rejected =
                java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        runConcurrentStorm(8, lane -> {
            for (int i = 0; i < iters; i++) {
                if (lane % 2 == 0) {
                    after(rail, "go", "You arrive at drawer 3.");
                } else {
                    after(rail, "go", "You arrive at fridge 1.");
                }
            }
            // 配额面：风暴后两状态都已试过 "go"——并发重试已试动作
            ToolCallInputs ti = act("go", null);
            rail.beforeToolCall(ctx(ti));
            if (ti.getToolResult() != null) {
                rejected.add("rejected");
            }
        }, errors);
        assertThat(errors).as("并行派发零异常").isEmpty();
        assertThat(rail.forest().size())
                .as("同指纹不双建分支（根+seed+drawer+fridge=4）")
                .isEqualTo(4);
        assertThat(rejected.size())
                .as("并发配额不超上限（两状态 × MAX_REJECTIONS=4 封顶）")
                .isLessThanOrEqualTo(2 * WorldSignatureRail.MAX_REJECTIONS);
    }

    @Test
    void telemetryCountsRejectionsRedirectsAndQuotaExhaust() {
        // 遥测三面（XM2 审计后补）：rejections / redirect_followed /
        // quota_exhausted——同状态同 obs 保持单一指纹，配额为状态级
        WorldSignatureRail rail = new WorldSignatureRail("t");
        rail.initialize(INIT);
        after(rail, "go", INIT);
        ToolCallInputs retryGo = act("go", null);
        rail.beforeToolCall(ctx(retryGo));
        assertThat(retryGo.getToolResult()).isNotNull();
        assertThat(rail.rejectionCount()).isEqualTo(1);
        // 被拒后改发不同动作 → 遵从 +1，pending 消账，新动作不被拒
        ToolCallInputs redirect = act("open", null);
        rail.beforeToolCall(ctx(redirect));
        assertThat(redirect.getToolResult()).isNull();
        assertThat(rail.redirectFollowCount()).isEqualTo(1);
        // "open" 也试过 → 首拒耗尽状态级配额第 2 格 → 再试 fail-open 直通
        after(rail, "open", INIT);
        ToolCallInputs retryOpen = act("open", null);
        rail.beforeToolCall(ctx(retryOpen));
        assertThat(retryOpen.getToolResult()).isNotNull();
        assertThat(rail.rejectionCount()).isEqualTo(2);
        ToolCallInputs exhausted = act("open", null);
        rail.beforeToolCall(ctx(exhausted));
        assertThat(exhausted.getToolResult()).isNull();
        assertThat(rail.quotaExhaustCount()).isEqualTo(1);
        assertThat(rail.rejectionCount()).isEqualTo(2);
        assertThat(rail.redirectFollowCount()).isEqualTo(1);
    }

    /**
     * 并发风暴执行器（G.MET.01 拆出——daemon 池+栅栏+超时收尾样板）。
     *
     * @param lanes 并发泳道数
     * @param task 泳道任务体（各自 await 栅栏后执行）
     * @param errors 异常收集（uncaught 与 execution 双通道）
     * @throws InterruptedException 主线程等待被中断
     */
    private static void runConcurrentStorm(final int lanes, final LaneTask task,
            final java.util.List<Exception> errors) throws InterruptedException {
        java.util.concurrent.ThreadFactory factory = r -> {
            Thread t = java.util.concurrent.Executors.defaultThreadFactory().newThread(r);
            t.setDaemon(true);
            t.setUncaughtExceptionHandler((th, e) ->
                    errors.add(new IllegalStateException("uncaught: " + e, e)));
            return t;
        };
        java.util.concurrent.ThreadPoolExecutor pool =
                new java.util.concurrent.ThreadPoolExecutor(lanes, lanes, 0L,
                        java.util.concurrent.TimeUnit.MILLISECONDS,
                        new java.util.concurrent.LinkedBlockingQueue<>(), factory);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
        for (int lane = 0; lane < lanes; lane++) {
            final int laneId = lane;
            futures.add(pool.submit(() -> {
                go.await();
                task.run(laneId);
                return null;
            }));
        }
        go.countDown();
        try {
            for (java.util.concurrent.Future<?> fu : futures) {
                fu.get(30, java.util.concurrent.TimeUnit.SECONDS);
            }
        } catch (java.util.concurrent.TimeoutException e) {
            assertThat(false).as("任务超时=fixture 失真").isTrue();
        } catch (java.util.concurrent.ExecutionException e) {
            errors.add(new IllegalStateException("execution: " + e.getCause(), e));
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 带泳道号的并发任务体（风暴执行器的参数面）。
     */
    interface LaneTask {
        /**
         * 执行泳道任务体。
         *
         * @param lane 泳道号（0..lanes-1）
         * @throws InterruptedException 等待被中断时
         */
        void run(int lane) throws InterruptedException;
    }
}
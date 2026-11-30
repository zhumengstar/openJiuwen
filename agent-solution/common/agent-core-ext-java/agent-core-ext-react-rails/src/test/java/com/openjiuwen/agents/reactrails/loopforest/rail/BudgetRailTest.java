/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.rail;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.agents.reactrails.loopforest.verification.VetoContract;
import com.openjiuwen.agents.reactrails.loopforest.verification.VetoRail;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * BudgetRail 承重测试——历史三连缺陷的钉子。
 *
 * <ul>
 *   <li>M2 计数下溢：拒绝路径从未占用槽位，afterToolCall 不得归还
 *       （旧实现无条件减 → activeBranches 负数 → 束宽闸被自己击穿）</li>
 *   <li>M3 异常泄漏：fork 抛异常时 AFTER 不触发，onToolException 必须归还</li>
 *   <li>M4 协议：拒绝必须预填 ToolMessage(content, toolCallId, name)——
 *       缺失则被跳过的 tool_call 无响应，下一个请求 API 400</li>
 * </ul>
 *
 * @since 2026-08
 */
class BudgetRailTest {
    private static AgentCallbackContext newForkCtx(Map<String, Object> extra) {
        ToolCall call = new ToolCall();
        call.setId("call_00_BUDGET");
        call.setName("fork_subtask");
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolCall(call);
        inputs.setToolName("fork_subtask");
        inputs.setToolArgs(Map.of("sub_goal", "explore"));
        return AgentCallbackContext.builder().agent(new Object()).inputs(inputs)
                .extra(extra).build();
    }

    private static ToolCallInputs inputsOf(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            throw new IllegalStateException("inputs 应为 ToolCallInputs: " + ctx.getInputs());
        }
        return inputs;
    }

    // ═══ M2：拒绝路径不计数下溢 ═══

    @Test
    void rejectedForkDoesNotUnderflowActiveBranches() {
        BudgetRail rail = new BudgetRail(1, 5, 0); // 束宽 1
        // 框架语义：每次工具调用一个独立 ctx/extra（before/after/exception 同 ctx）
        Map<String, Object> extraFirst = new HashMap<>();
        Map<String, Object> extraActive = new HashMap<>();
        Map<String, Object> extraRejected1 = new HashMap<>();
        Map<String, Object> extraRejected2 = new HashMap<>();

        // 第一次 fork 放行并完成
        AgentCallbackContext first = newForkCtx(extraFirst);
        rail.beforeToolCall(first);
        assertThat(rail.getActiveBranches()).isEqualTo(1);
        rail.afterToolCall(first);
        assertThat(rail.getActiveBranches()).isZero();

        // 打满束宽：放行 1 个，拒绝 2 个
        AgentCallbackContext active = newForkCtx(extraActive);
        rail.beforeToolCall(active);
        assertThat(rail.getActiveBranches()).isEqualTo(1);
        AgentCallbackContext rejected1 = newForkCtx(extraRejected1);
        rail.beforeToolCall(rejected1);
        AgentCallbackContext rejected2 = newForkCtx(extraRejected2);
        rail.beforeToolCall(rejected2);
        assertThat(rail.getRejections()).isEqualTo(2);

        // 关键断言：被拒调用的 afterToolCall 不得归还槽位（旧实现 → -1）
        rail.afterToolCall(rejected1);
        rail.afterToolCall(rejected2);
        assertThat(rail.getActiveBranches()).as("拒绝路径未占用槽位——归还后不得下溢为负").isEqualTo(1);

        // 活跃调用完成后正常归零
        rail.afterToolCall(active);
        assertThat(rail.getActiveBranches()).isZero();
    }

    // ═══ M3：异常路径归还槽位 ═══

    @Test
    void forkExceptionReleasesSlotViaOnToolException() {
        BudgetRail rail = new BudgetRail(2, 5, 0);
        Map<String, Object> extra = new HashMap<>();

        AgentCallbackContext allowed = newForkCtx(extra);
        rail.beforeToolCall(allowed);
        assertThat(rail.getActiveBranches()).isEqualTo(1);

        // 子 agent 抛异常：AFTER 不触发，onToolException 兜底归还
        rail.onToolException(allowed);
        assertThat(rail.getActiveBranches()).as("异常路径必须归还槽位——泄漏满 W 次后分叉永久瘫痪").isZero();

        // 幂等：重复异常回调不得再次归还（下溢防护）
        rail.onToolException(allowed);
        assertThat(rail.getActiveBranches()).isZero();
    }

    // ═══ M4 + D4：拒绝预填 ToolMessage 协议 + 三因拆真话 ═══

    @Test
    void rejectedForkPreFillsToolMessageWithCallId() {
        BudgetRail rail = new BudgetRail(1, 5, 0);
        Map<String, Object> extra = new HashMap<>();

        AgentCallbackContext active = newForkCtx(extra);
        rail.beforeToolCall(active); // 占满束宽
        Map<String, Object> extraRejected = new HashMap<>();
        AgentCallbackContext rejected = newForkCtx(extraRejected);
        rail.beforeToolCall(rejected); // 被拒

        ToolCallInputs inputs = inputsOf(rejected);
        assertThat(inputs.getToolMsg()).as("拒绝必须预填 ToolMessage——否则被跳过的 tool_call 无响应 → API 400").isNotNull();
        assertThat((ToolMessage.class.cast(inputs.getToolMsg())).getToolCallId()).as("toolCallId 必须回指被拒调用")
                .isEqualTo("call_00_BUDGET");
        String msg = String.valueOf((ToolMessage.class.cast(inputs.getToolMsg())).getContent());
        // D4 beamwidth 变体：数字承重事实 + 指导性降级（web 搜索仍可用）
        assertThat(msg).as("束宽拒绝=暂时性真话：槽位事实 + 导流继续当前分支").contains("Fork not started: 1 of 1 branch slots are active")
                .contains("a slot frees when a branch finishes")
                .contains("Continue the current branch with what has already been collected")
                .contains("web searches remain available");
        // 负向断言：beamwidth 永不出现终局措辞（暂时性真话的承重面）
        assertThat(msg).as("beamwidth 是暂时性——永不出现终局措辞").doesNotContain("no further forks").doesNotContain("final");
        assertThat(rejected.getExtra().get("_skip_tool")).isEqualTo(Boolean.TRUE);
    }

    @Test
    void exhaustedForkCarriesFinalityOnlyOnSecondRejection() {
        BudgetRail rail = new BudgetRail(2, 1, 0); // 总 fork 上限 1
        Map<String, Object> extraA = new HashMap<>();
        AgentCallbackContext first = newForkCtx(extraA);
        rail.beforeToolCall(first); // 放行（用掉唯一配额）
        rail.afterToolCall(first); // 归还槽位

        // 第一次 exhausted 拒绝：无终局标记
        Map<String, Object> extraR1 = new HashMap<>();
        AgentCallbackContext r1 = newForkCtx(extraR1);
        rail.beforeToolCall(r1);
        String msg1 = String.valueOf((ToolMessage.class.cast(inputsOf(r1).getToolMsg())).getContent());
        assertThat(msg1).as("exhausted 拒绝带配额数字；首次拒绝无终局标记").contains("fork limit (1 of 1) is reached")
                .contains("no further forks will be granted").doesNotContain("This decision is final");

        // 第二次拒绝：终局标记出现
        Map<String, Object> extraR2 = new HashMap<>();
        AgentCallbackContext r2 = newForkCtx(extraR2);
        rail.beforeToolCall(r2);
        String msg2 = String.valueOf((ToolMessage.class.cast(inputsOf(r2).getToolMsg())).getContent());
        assertThat(msg2).as("二次拒绝起附终局标记（dsh 3/5/8 升级思想的降维）").contains("This decision is final for this run.");
    }

    @Test
    void tokenBudgetRejectionIsHonestWithoutNumbers() {
        BudgetRail rail = new BudgetRail(2, 5, 100);
        rail.recordTokens(200); // 超池
        Map<String, Object> extra = new HashMap<>();
        AgentCallbackContext rejected = newForkCtx(extra);
        rail.beforeToolCall(rejected);
        String msg = String.valueOf((ToolMessage.class.cast(inputsOf(rejected).getToolMsg())).getContent());
        assertThat(msg).as("token 池是估计值——拒绝文案不带数字（诚实）但带终局语义").contains("token budget cannot cover another fork")
                .doesNotContain("(").contains("Continue the current branch");
    }

    // ═══ 放行路径不设 skip、不预填消息 ═══

    @Test
    void allowedForkPassesThroughCleanly() {
        BudgetRail rail = new BudgetRail(2, 5, 0);
        Map<String, Object> extra = new HashMap<>();

        AgentCallbackContext allowed = newForkCtx(extra);
        rail.beforeToolCall(allowed);

        assertThat(extra).doesNotContainKey("_skip_tool");
        assertThat(inputsOf(allowed).getToolMsg()).isNull();
        assertThat(rail.getTotalForks()).isEqualTo(1);
    }

    /**
     * instanceof 入口守卫：非 ToolCallInputs 输入 no-op——与
     * ConvergenceRail 同形守卫已测形成矩阵对称）。
     */
    @Test
    void nonToolCallInputsAreNoOpForBudgetAndVetoRails() {
        BudgetRail budget = new BudgetRail(2, 3, 0);
        ModelCallInputs mci = ModelCallInputs
                .builder().build();
        Map<String, Object> extra = new java.util.HashMap<>();
        budget.beforeToolCall(
                AgentCallbackContext.builder().agent(new Object()).inputs(mci).extra(extra).build());
        assertThat(extra).as("BudgetRail 非 ToolCallInputs → 无副作用").isEmpty();
        VetoRail veto = new VetoRail(new VetoContract(Map.of("write_artifact", Set.of("baseline"))), "rej");
        Map<String, Object> extra2 = new java.util.HashMap<>();
        veto.beforeToolCall(
                AgentCallbackContext.builder().agent(new Object()).inputs(mci).extra(extra2).build());
        assertThat(extra2).as("VetoRail 非 ToolCallInputs → 无副作用").isEmpty();
        assertThat(veto.getVetoCount()).isZero();
    }

    /**
     * token 池准入边界：used==cap 恰拒与未超放行两角——
     * 经 recordTokens 直充（API 预留面——离线测试即其唯一消费者）。
     */
    @Test
    void tokenPoolBoundaryExactCapRejectsAndBelowAdmits() {
        BudgetRail rail = new BudgetRail(2, 5, 3);
        rail.recordTokens(3);
        Map<String, Object> extra = new java.util.HashMap<>();
        AgentCallbackContext rejected = newForkCtx(extra);
        rail.beforeToolCall(rejected);
        assertThat(rejected.getExtra().get("_skip_tool")).as("used==cap 恰等边界 → 拒（含端点）").isEqualTo(Boolean.TRUE);
        BudgetRail rail2 = new BudgetRail(2, 5, 3);
        rail2.recordTokens(2);
        Map<String, Object> extra2 = new java.util.HashMap<>();
        AgentCallbackContext allowed = newForkCtx(extra2);
        rail2.beforeToolCall(allowed);
        assertThat(allowed.getExtra().get("_skip_tool")).as("未超 → 放行").isNull();
        assertThat(allowed.getExtra().get("_budget_fork_allowed")).as("放行标记在").isEqualTo(Boolean.TRUE);
    }

    /**
     * 工具判别闸：非 fork 工具须完全 no-op。
     */
    @Test
    void nonForkToolIsCompleteNoOp() {
        BudgetRail rail = new BudgetRail(2, 3, 0);
        ToolCall call = new ToolCall();
        call.setId("call_web_1");
        call.setName("web_search");
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolCall(call);
        inputs.setToolName("web_search");
        inputs.setToolArgs(Map.of("query", "gdp"));
        Map<String, Object> extra = new java.util.HashMap<>();
        AgentCallbackContext ctx = AgentCallbackContext.builder().agent(new Object()).inputs(inputs)
                .extra(extra).build();
        rail.beforeToolCall(ctx);
        assertThat(extra).as("非 fork 工具：无 skip 无放行标记").isEmpty();
        assertThat(rail.getActiveBranches()).as("计数零变化").isZero();
        rail.afterToolCall(ctx);
        assertThat(rail.getActiveBranches()).as("release 亦 no-op（无下溢）").isZero();
    }

    /**
     * 并发准入压力：宿主单轮多 tool_calls 并行
     * 派发下，束宽 W=4 必须是硬上界——32 线程并发申请，任一时刻活跃分支不得越 W；
     * 放行+拒绝守恒=32（束宽维度在量峰-还槽竞态窗口内可合法拒绝，非缺陷）。
     *
     * @throws Exception 线程池中断或执行异常（测试便利声明）
     */
    @Test
    void concurrentForkAdmissionNeverExceedsBeamWidth() throws Exception {
        int width = 4;
        BudgetRail rail = new BudgetRail(width, 64, 0);
        java.util.List<java.util.concurrent.Future<Integer>> futures = new java.util.ArrayList<>();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(32);
        java.util.concurrent.atomic.AtomicInteger maxObserved = new java.util.concurrent.atomic.AtomicInteger();
        try {
            for (int i = 0; i < 32; i++) {
                futures.add(pool.submit(() -> {
                    Map<String, Object> extra = new java.util.HashMap<>();
                    AgentCallbackContext ctx = newForkCtx(extra);
                    rail.beforeToolCall(ctx);
                    if (Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool"))) {
                        return 0; // 拒绝路径（量峰-还槽竞态窗口内可合法出现——见下方守恒断言注记）
                    }
                    try {
                        int now = rail.getActiveBranches();
                        maxObserved.accumulateAndGet(now, Math::max);
                        return 1;
                    } finally {
                        rail.afterToolCall(ctx); // 即还槽——宽度恒有空位，32 申请应全放行
                    }
                }));
            }
            int admitted = 0;
            for (java.util.concurrent.Future<Integer> f : futures) {
                admitted += f.get();
            }
            // 守恒断言（R3 M6/M7 修正：'32 全放行'是调度运气不是契约——量完即还槽
            // 的竞态窗口内束宽可合法拒绝。契约保证的是放行+拒绝=32 与峰值≤束宽）
            assertThat(admitted + rail.getRejections()).as("放行 + 拒绝 = 32（守恒——无丢失无重复计入）").isEqualTo(32);
            assertThat(maxObserved.get()).as("并发下活跃分支峰值不得越束宽（TOCTOU 治本承重）").isLessThanOrEqualTo(width);
        } finally {
            pool.shutdownNow();
        }
    }

    @org.junit.jupiter.api.Test
    void afterModelCallAccumulatesUsageIntoTokenBudget() {
        // R1-F4 deferred 兑现的承重：usage 经 afterModelCall 进预算池——
        // maxTotalTokens 从此真实生效（此前 API 零调用方）
        BudgetRail rail = new BudgetRail(2, 5, 100);
        var am = new com.openjiuwen.core.foundation.llm.schema.AssistantMessage();
        var usage = new com.openjiuwen.core.foundation.llm.schema.UsageMetadata();
        usage.setTotalTokens(60);
        am.setUsageMetadata(usage);
        ModelCallInputs mi = new ModelCallInputs();
        mi.setResponse(am);
        AgentCallbackContext ctx = AgentCallbackContext.builder().agent(new Object())
                .inputs(mi)
                .extra(new HashMap<>()).build();
        rail.afterModelCall(ctx);
        org.assertj.core.api.Assertions.assertThat(rail.getTotalTokensUsed()).as("usage 总量累加进预算池").isEqualTo(60);
        rail.afterModelCall(ctx);
        org.assertj.core.api.Assertions.assertThat(rail.getTotalTokensUsed()).isEqualTo(120);
        org.assertj.core.api.Assertions.assertThat(rail.isBudgetExhausted()).as("token 上限真实生效（120>100）").isTrue();
    }
}
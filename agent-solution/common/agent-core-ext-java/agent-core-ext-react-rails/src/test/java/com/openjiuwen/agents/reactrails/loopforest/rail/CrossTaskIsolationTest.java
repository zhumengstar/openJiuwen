/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.rail;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.loopforest.fork.ForkOrchestrator;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;
import com.openjiuwen.agents.reactrails.loopforest.verification.VetoContract;
import com.openjiuwen.agents.reactrails.loopforest.verification.VetoRail;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * 跨任务隔离承重测试。
 *
 * <p>锁定的回归：同一装配连续执行多个任务时，task-A 的分支树/候选结果/预算计数/
 * winner/否决计数不得泄入 task-B。清零入口=各组件 beginRun + rail 的 beforeInvoke。
 *
 * <p><b>测试边界（诚实）</b>：beforeInvoke 事件→rail 派发由 agent-core 框架契约保证
 * （RailExecutor），本类锁的是清零语义非派发链；派发链由装配冒烟与真 LLM e2e 覆盖。
 *
 * @since 2026-08
 */
class CrossTaskIsolationTest {
    private static AgentCallbackContext bareCtx() {
        return AgentCallbackContext.builder().agent(new Object()).inputs(null).extra(new HashMap<>())
                .build();
    }

    private static AgentCallbackContext vetoCtx() {
        ToolCall call = new ToolCall();
        call.setId("call_iso_veto");
        call.setName("write_report");
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolCall(call);
        inputs.setToolName("write_report");
        inputs.setToolArgs(Map.of("findings", "x", "rogue_field", "y"));
        return AgentCallbackContext.builder().agent(new Object()).inputs(inputs).extra(new HashMap<>())
                .build();
    }

    private static AgentCallbackContext finalAnswerCtx() {
        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setResponse(textAnswer());
        return AgentCallbackContext.builder().agent(new Object()).inputs(inputs).extra(new HashMap<>())
                .build();
    }

    private static AssistantMessage textAnswer() {
        AssistantMessage am = new AssistantMessage();
        am.setContent("synthesis");
        return am;
    }

    // ═══ 数据层/执行层：RunLifecycleRail 代管清零 ═══

    // ═══ VetoRail：否决计数隔离 ═══

    @Test
    void vetoRailBeforeInvokeResetsCount() {
        VetoRail rail = new VetoRail(new VetoContract(Map.of("write_report", Set.of("findings", "sources"))),
                "rejected");
        // task-A：契约外写入 → veto（前置断言）
        rail.beforeToolCall(vetoCtx());
        assertThat(rail.getVetoCount()).as("前置：task-A 已有否决").isEqualTo(1);

        // task-B 开始
        rail.beforeInvoke(bareCtx());

        assertThat(rail.getVetoCount()).as("task-B 否决计数清零").isZero();
    }

    @Test
    void productionFrozenForkClosureSurvivesTaskBoundary() {
        // 承重：生产形态=闭包装配期只取一次，任务边界
        // （beforeInvoke 清森林）后 fork 必须仍工作——旧急切建根+冻结 rootId
        // 在此形态恒抛 parent branch not found（测试因每次重取闭包而漏）
        TraceForest forest = new TraceForest();
        ForkOrchestrator orch = new ForkOrchestrator(forest);
        RunLifecycleRail rail = new RunLifecycleRail(forest, orch);
        // 生产装配：registerOnto 时取一次闭包（此后不再取）
        var executor = orch.forkingFromRoot((in, goal) -> "forked:" + in);
        executor.execute("in", "goal");
        assertThat(forest.size()).as("task-A：装配期首次 fork 建根+分支").isEqualTo(2);
        // 任务边界：beginRun 清森林（RunLifecycleRail）
        rail.beforeInvoke(bareCtx());
        assertThat(forest.isEmpty()).isTrue();
        // task-B：同一冻结闭包再 fork——不得抛 parent branch not found
        var result = executor.execute("in2", "goal2");
        assertThat(result).as("task-B：冻结闭包跨任务边界仍可用（输入穿透证新执行）").isEqualTo("forked:in2");
        assertThat(forest.size()).as("task-B：根重建+新分支登记").isEqualTo(2);
        assertThat(forest.roots()).hasSize(1);
    }

    @Test
    void concurrentFirstForksProduceSingleRoot() throws Exception {
        // 承重：并行双 fork 同时空森林——单根（防双根 race）
        TraceForest forest = new TraceForest();
        ForkOrchestrator orch = new ForkOrchestrator(forest);
        var exec = orch.forkingFromRoot((in, goal) -> "r");
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        Runnable fork = () -> {
            try {
                go.await();
                exec.execute("in", "goal");
            } catch (InterruptedException e) {
                // 同步 submit 场景不受真中断——不恢复标志
            }
        };
        java.util.concurrent.ThreadFactory factory = r -> {
            Thread t = java.util.concurrent.Executors.defaultThreadFactory().newThread(r);
            t.setDaemon(true);
            return t;
        };
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(2, 2, 0L,
                java.util.concurrent.TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>(), factory);
        java.util.concurrent.Future<?> fa = pool.submit(fork);
        java.util.concurrent.Future<?> fb = pool.submit(fork);
        go.countDown();
        try {
            fa.get(5, java.util.concurrent.TimeUnit.SECONDS);
            fb.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException | java.util.concurrent.ExecutionException
                | java.util.concurrent.TimeoutException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdownNow();
        }
        assertThat(forest.roots()).as("并行首 fork 单根（synchronized ensureRoot）").hasSize(1);
        assertThat(forest.size()).as("根+两分支").isEqualTo(3);
    }
}
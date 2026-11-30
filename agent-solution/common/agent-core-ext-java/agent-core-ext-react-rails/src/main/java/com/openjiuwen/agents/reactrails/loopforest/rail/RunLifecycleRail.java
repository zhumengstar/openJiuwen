/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.rail;

import com.openjiuwen.agents.reactrails.loopforest.fork.ForkOrchestrator;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;

/**
 * 运行生命周期 rail——跨任务隔离的统一入口。
 *
 * <p>Hook {@code beforeInvoke}：宿主每次任务开始，清零非 rail 组件的跨任务状态：
 * <ul>
 *   <li>{@link TraceForest#beginRun}——分支树与索引</li>
 *   <li>{@link ForkOrchestrator#beginRun}——分支结果候选集</li>
 * </ul>
 *
 * <p><b>职责划分</b>：rail 组件（VetoRail/BudgetRail/ConvergenceRail/ReAnchorRail/ContextBudgetRail/ContinuationRail）各自
 * override {@code beforeInvoke} 清自己的状态（自治）；本 rail 只代管
 * 非 rail 的数据层/执行层组件——它们没有回调钩子位。
 *
 * <p><b>清零时机的安全性</b>（已核实）：fork 子任务经
 * {@code SubAgentExecutor.execute} 派发（SAM 直调），不经宿主 invoke 链——
 * beforeInvoke 不会被任务内的子分叉误触发。时序契约：beforeInvoke 在
 * 下一任务的任何工具派发之前执行，宿主每轮 join 全部 tool future——
 * 清零时刻无在途写者（TraceForest.beginRun 的前置条件由此满足）。
 *
 * <p><b>并发契约</b>：rail 相位回调（beforeToolCall/afterToolCall 等）在
 * 单轮多 tool_calls 并行派发时可并发到达——各 rail 自负责自身线程安全；
 * 需要与森林清零协同状态的组件应在本协议内（如 ForkOrchestrator 的
 * beginRun 同钩清 stale 指针），协议外的持有者清零后分支引用失效。
 *
 * <p><b>Honest boundary</b>：
 * <ul>
 *   <li>同宿主嵌套 invoke（一次任务内部再 invoke 同一宿主）会误清——属病态用法，
 *       本 rail 不防御（防御需 runId 嵌套追踪，属 ForestStateManager 演进范围）</li>
 *   <li>不含 ForestStateManager 的完整生命周期（completeRun/archiveRun/RunSnapshot）——
 *       本 rail 只做 beginRun 清零的最小治本</li>
 * </ul>
 *
 * @since 2026-08
 */
public final class RunLifecycleRail extends AgentRail {
    private final TraceForest forest;

    private final ForkOrchestrator orchestrator;

    /**
     * 构造 RunLifecycleRail。
     *
     * @param forest 被代管清零的轨迹森林
     * @param orchestrator 被代管清零的 fork 编排器
     */
    public RunLifecycleRail(TraceForest forest, ForkOrchestrator orchestrator) {
        this.forest = forest;
        this.orchestrator = orchestrator;
    }

    /**
     * 宿主任务开始——非 rail 组件跨任务状态清零。
     *
     * @param ctx 回调上下文（本实现不读——清零无条件）
     */
    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        forest.beginRun();
        orchestrator.beginRun();
    }
}
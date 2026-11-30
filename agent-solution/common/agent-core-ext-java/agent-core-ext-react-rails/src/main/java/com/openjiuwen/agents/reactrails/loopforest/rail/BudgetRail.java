/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.rail;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 束宽/预算 rail——graph-loop 的资源管理器（S4 预算存量的 rail 化）。
 *
 * <p>管理三个维度的资源上限：
 * <ul>
 *   <li><b>束宽 W</b>：最大同时活跃分支数（fork 超过 W → 拒绝新 fork）</li>
 *   <li><b>总 fork 次数</b>：防止无限扇出（全局上限，无论是否收敛）</li>
 *   <li><b>预算 token 池</b>：所有分支共享的 token 上限（跨分支公平性）</li>
 * </ul>
 *
 * <p><b>系统论依据</b>（graph-loop-systems-dynamics）：
 * S4 预算存量 = 单调递减硬界，所有防死循环的硬闸。
 * 单分支 loop 只需 token 上限；graph 多分支需要**共享资源管理**。
 *
 * <p><b>Hook 位置</b>：beforeToolCall 拦截 fork_subtask（束宽/总次数），
 * token 池维度已接线（afterModelCall 读 usage 累加——R1-F4 的 deferred 兑现）。
 *
 * <p><b>Honest boundary</b>：
 * <ul>
 *   <li>MVP 不做 ε 硬配额（强制非优势分支的预算比例）——需要收敛信号配合</li>
 *   <li>Token 池是估计值（由 LLM usage 累计），非实时精确</li>
 *   <li>不管理单分支的 token（由宿主 ReActAgent 自身的 maxIterations 管控）</li>
 * </ul>
 *
 * @since 2026-08
 */
public class BudgetRail extends AgentRail {
    /** fork 工具名（与 GraphLoopRails 注册名一致）。 */
    public static final String FORK_TOOL_NAME = "fork_subtask";

    /** extra 标记：本次 fork 调用经本 rail 放行（拒绝路径从未占用故不归还；放行后异常由 onToolException 归还）。 */
    static final String ALLOWED_EXTRA_KEY = "_budget_fork_allowed";

    private final int maxBeamWidth;
    private final int maxTotalForks;
    private final long maxTotalTokens;

    private final AtomicInteger activeBranches = new AtomicInteger(0);
    private final AtomicInteger totalForks = new AtomicInteger(0);
    private final java.util.concurrent.atomic.AtomicLong totalTokensUsed = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicInteger rejections =
            new java.util.concurrent.atomic.AtomicInteger();

    /** 准入临界区锁（束宽/总额/计数原子性——见 beforeToolCall 准入临界区注记）。 */
    private final Object admissionLock = new Object();

    /** D4 三因拆真话的模板渲染器（prompts/budget-fork-*.txt 外置，MR !66）。 */
    private final com.openjiuwen.agents.reactrails.loopforest.search.PromptTemplates templates =
            new com.openjiuwen.agents.reactrails.loopforest.search.PromptTemplates();

    /**
     * 构造 BudgetRail。
     *
     * @param maxBeamWidth  最大同时活跃分支数（束宽 W）
     * @param maxTotalForks 最大总 fork 次数
     * @param maxTotalTokens 所有分支共享的 token 上限（0=不限）
     */
    public BudgetRail(int maxBeamWidth, int maxTotalForks, long maxTotalTokens) {
        this.maxBeamWidth = maxBeamWidth;
        this.maxTotalForks = maxTotalForks;
        this.maxTotalTokens = maxTotalTokens;
    }

    /**
     * token 维接线（R1-F4 deferred 兑现）：模型调用的 usage 总量累加进预算池——
     * maxTotalTokens 从此真实生效（此前 API 零调用方，声称有维度从未计数）。
     *
     * @param ctx 回调上下文（承载本轮模型响应的 usage）
     */
    @Override
    public void afterModelCall(com.openjiuwen.core.singleagent.rail.AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof com.openjiuwen.core.singleagent.rail.ModelCallInputs inputs)) {
            return;
        }
        if (inputs.getResponse() instanceof com.openjiuwen.core.foundation.llm.schema.AssistantMessage am
                && am.getUsageMetadata() != null) {
            int total = am.getUsageMetadata().getTotalTokens();
            if (total > 0) {
                recordTokens(total);
            }
        }
    }

    /**
     * 跨任务隔离：宿主每次任务开始清零预算计数。
     *
     * <p>语义：一次宿主 invoke = 一次 run = 一份独立预算。task-A 消耗的 fork/token
     * 不影响 task-B；异常中断遗留的 activeBranches 泄漏一并归零。
     *
     * @param ctx 回调上下文（本实现不读——清零无条件）
     */
    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        activeBranches.set(0);
        totalForks.set(0);
        totalTokensUsed.set(0);
        rejections.set(0);
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        Object inputsObj = ctx.getInputs();
        if (!(inputsObj instanceof ToolCallInputs inputs)) {
            return;
        }
        // 只拦截 fork_subtask
        if (!FORK_TOOL_NAME.equals(inputs.getToolName())) {
            return;
        }
        // 准入临界区：宿主对单轮多 tool_calls
        // 并行派发到共享池（agent-core 0.1.14.post1 实测），check-then-act 在
        // 并发 fork 下可越闸——判定与计数必须同临界区原子完成
        String reasonKey = null;
        synchronized (admissionLock) {
            if (activeBranches.get() >= maxBeamWidth) {
                reasonKey = "beamwidth";
            } else if (totalForks.get() >= maxTotalForks) {
                reasonKey = "exhausted";
            } else if (maxTotalTokens > 0 && totalTokensUsed.get() >= maxTotalTokens) {
                reasonKey = "tokens";
            } else {
                // 允许 fork——计数在锁内（仅放行调用会在完成/异常时归还槽位，
                // 拒绝路径从未占用——防止 afterToolCall 无条件归还造成计数下溢）
                activeBranches.incrementAndGet();
                totalForks.incrementAndGet();
            }
        }
        // 拒绝的渲染/预填在锁外（R3 m7：拒绝恰是并发突发主路径——模板渲染含
        // classpath I/O 不得持进准入锁；rejections 已原子，锁外递增无一致性破口）
        if (reasonKey != null) {
            rejectFork(ctx, inputs, reasonKey);
            return;
        }
        Map<String, Object> extra = ctx.getExtra();
        if (extra != null) {
            extra.put(ALLOWED_EXTRA_KEY, Boolean.TRUE);
        }
    }

    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        releaseIfAllowed(ctx);
    }

    @Override
    public void onToolException(AgentCallbackContext ctx) {
        // 异常路径 AFTER_TOOL_CALL 不触发（RailExecutor 字节码实证：仅正常完成才 fire）
        // ——必须在此归还槽位，否则每次 fork 异常泄漏 1 槽，泄漏满 W 次分叉永久瘫痪
        releaseIfAllowed(ctx);
    }

    /**
     * 归还放行过的 fork 槽位（幂等——按 ALLOWED 标记判定，拒绝/重复归还无效）。
     *
     * @param ctx 回调上下文
     */
    private void releaseIfAllowed(AgentCallbackContext ctx) {
        Object inputsObj = ctx.getInputs();
        if (!(inputsObj instanceof ToolCallInputs inputs) || !FORK_TOOL_NAME.equals(inputs.getToolName())) {
            return;
        }
        Map<String, Object> extra = ctx.getExtra();
        if (extra == null || !Boolean.TRUE.equals(extra.remove(ALLOWED_EXTRA_KEY))) {
            return; // 拒绝路径或已归还——不重复减
        }
        activeBranches.decrementAndGet();
    }

    /**
     * 记录 token 使用量（宿主在 LLM 调用后调用）。
     *
     * @param tokens 本轮 token 用量
     */
    public void recordTokens(long tokens) {
        totalTokensUsed.accumulateAndGet(tokens, Long::sum);
    }

    /**
     * 预算是否已耗尽。
     *
     * @return true 如果 token 池已超限
     */
    public boolean isBudgetExhausted() {
        return maxTotalTokens > 0 && totalTokensUsed.get() >= maxTotalTokens;
    }

    /**
     * 获取当前活跃分支数。
     *
     * @return 活跃分支计数
     */
    public int getActiveBranches() {
        return activeBranches.get();
    }

    /**
     * 获取总 fork 次数。
     *
     * @return fork 总计数
     */
    public int getTotalForks() {
        return totalForks.get();
    }

    /**
     * 获取被拒绝的 fork 次数。
     *
     * @return 拒绝计数
     */
    public int getRejections() {
        return rejections.get();
    }

    /**
     * 获取已使用的 token 总量。
     *
     * @return token 使用计数
     */
    public long getTotalTokensUsed() {
        return totalTokensUsed.get();
    }

    private void rejectFork(AgentCallbackContext ctx, ToolCallInputs inputs, String reasonKey) {
        rejections.incrementAndGet();
        // 跳过 fork 执行 + 告知模型原因（这不是零提及场景——资源限制需要可理解）
        Map<String, Object> extra = ctx.getExtra();
        if (extra != null) {
            extra.put(com.openjiuwen.agents.reactrails.loopforest.verification.VetoRail.SKIP_TOOL_EXTRA_KEY,
                    Boolean.TRUE);
        }
        String message = renderRejection(reasonKey);
        inputs.setToolResult(
                Map.of("error", message, "suggestion", "continue the current branch with what has been collected"));
        // ToolMessage 协议（content, toolCallId, name）——缺 toolMsg 时被跳过的
        // tool_call 无响应消息，下一个请求 API 400（与 VetoRail 同病灶，字节码实证）
        String callId = (ToolCall.class.cast(inputs.getToolCall())) != null
                ? (ToolCall.class.cast(inputs.getToolCall())).getId()
                : null;
        inputs.setToolMsg(new ToolMessage(message, callId, inputs.getToolName()));
    }

    /**
     * D4 三因拆真话渲染：beamwidth=暂时性（槽位会释放，永不出现终局措辞）；
     * exhausted/tokens=永久性（二次拒绝起附终局标记）；数字只在可承重处出现
     * （beamwidth 的 {active}/{width} 与 exhausted 的 {used}/{cap}；tokens 是
     * 估计值不带数字——诚实）。
     *
     * @param reasonKey beamwidth / exhausted / tokens
     * @return 渲染后拒绝文案
     */
    private String renderRejection(String reasonKey) {
        String reasonLine;
        switch (reasonKey) {
            case "beamwidth" -> reasonLine = templates.render("budget-fork-reason-beamwidth.txt",
                    Map.of("active", String.valueOf(activeBranches.get()), "width", String.valueOf(maxBeamWidth)));
            case "exhausted" -> reasonLine = templates.render("budget-fork-reason-exhausted.txt",
                    Map.of("used", String.valueOf(totalForks.get()), "cap", String.valueOf(maxTotalForks)));
            case "tokens" -> reasonLine = templates.render("budget-fork-reason-tokens.txt", Map.of());
            default -> reasonLine = "Fork not started: resource limit reached.";
        }
        String finalityNote = ("exhausted".equals(reasonKey) || "tokens".equals(reasonKey)) && rejections.get() >= 2
                ? templates.render("budget-fork-final-note.txt", Map.of())
                : "";
        return templates.render("budget-fork-rejection.txt",
                Map.of("reasonLine", reasonLine.trim(), "finalityNote", finalityNote));
    }
}
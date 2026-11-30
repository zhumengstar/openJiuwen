/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.reanchor;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

/**
 * 续跑 rail——终态语义对齐（文本意图兜底，B 臂机制的续跑半）。
 *
 * <p><b>治什么</b>：框架"无 tool_calls 即终答"的默认语义会把模型的中途推理文本轮
 * （"let me read the file first..."）误判为任务完成——实验实证的 A 臂损失源之一。
 * 本 rail 复刻宽容终态判定：三种非终答形态全部续跑——
 * <ul>
 *   <li>响应 null/异型（主循环非-AssistantMessage 分支空 answer 退出的根因）</li>
 *   <li>无 tool_calls 的文本轮（含空 content——模型在思考没在收工）</li>
 * </ul>
 * 续跑走 pushSteering（框架 hasPendingSteering→continue 分支自动续跑——源码实证）。
 *
 * <p><b>完成标记约定</b>：模型回复含 completionMarker（默认 "DONE"）视为真终答，
 * 不再续跑——把"说完了没有"的定义权交给标记而非文本轮形态。
 *
 * <p><b>与 ReAnchorRail 的关系</b>：互补且零耦合——重锚管"跑偏拉回"，本 rail 管
 * "没跑完别停"。可独立挂载（只要续跑不要契约信号的宿主）。
 *
 * <p><b>跨任务隔离</b>：beforeInvoke 清零续跑计数。
 *
 * @since 2026-08
 */
public final class ContinuationRail extends AgentRail {
    /** 默认完成标记（实验协议冻结值）。 */
    public static final String DEFAULT_COMPLETION_MARKER = "DONE";

    private final String completionMarker;
    private final String artifactPath;

    private int continuations;

    /**
     * 构造续跑 rail（默认完成标记）。
     *
     * @param artifactPath 主工件路径（续跑指令面引用）
     */
    public ContinuationRail(String artifactPath) {
        this(artifactPath, DEFAULT_COMPLETION_MARKER);
    }

    /**
     * 构造续跑 rail。
     *
     * @param artifactPath 主工件路径（续跑指令面引用）
     * @param completionMarker 完成标记（回复含此标记视为真终答）
     */
    public ContinuationRail(String artifactPath, String completionMarker) {
        this.artifactPath = artifactPath;
        this.completionMarker = completionMarker;
    }

    /**
     * 跨任务隔离：宿主任务开始清零续跑计数。
     *
     * @param ctx 回调上下文（本实现不读——清零无条件）
     */
    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        continuations = 0;
    }

    /**
     * 终态判定：bare 轮（无 tool_calls/异型）且无完成标记 → push 续跑 steering。
     *
     * @param ctx 回调上下文（承载本轮模型响应）
     */
    @Override
    public void afterModelCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ModelCallInputs mi)) {
            return;
        }
        boolean bare;
        String text = "";
        if (mi.getResponse() instanceof AssistantMessage am) {
            bare = am.getToolCalls() == null || am.getToolCalls().isEmpty();
            text = String.valueOf(am.getContent());
        } else {
            bare = true; // null/异型响应——模型空返回显然没完成
        }
        if (bare && !text.contains(completionMarker)) {
            ctx.pushSteering(continuationMessage());
            continuations++;
        }
    }

    private String continuationMessage() {
        return "Continue: keep using the tools to complete the task. " + "When finished, write the final artifact ("
                + artifactPath + ") and end your reply with " + completionMarker + ".";
    }

    /**
     * 续跑触发计数（遥测——实验/运维消费）。
     *
     * @return 续跑计数
     */
    public int continuations() {
        return continuations;
    }
}
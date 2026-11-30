/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.da.handler.DaRuntimeConfigRegistry;

/**
 * 运行时配置快照消费 Rail——任务载荷 runtimeConfig 的生效点。
 *
 * <p>beforeInvoke：按会话解析快照（DaRuntimeConfigRegistry），写入 ctx.extra
 * 暂存（hooks 快照的执行语义随 hooks 承接特性落地，本期只建档），并把快照
 * 中的 MCP 工具挂到当前执行 Agent（同实例指纹不变幂等、变化先卸后挂）。
 * task-loop 多轮共享同一 Agent 实例，beforeInvoke 每轮幂等空转，不在
 * invoke 粒度清理注册表。首次 beforeInvoke 记录 conversationId（任务
 * 内不变），供 uninit 销档用。</p>
 *
 * <p>uninit：Agent 销毁钩子（任务粒度）——摘除 MCP 工具视图并销档
 * DaRuntimeConfigRegistry 条目，防 MCP 凭据在注册表内长期驻留。</p>
 *
 * @since 0.1.4
 */
public class DaRuntimeConfigRail extends AgentRail {
    /** ctx.extra 暂存键。 */
    public static final String EXTRA_KEY = "da.runtime.config";

    /** 任务的会话 id（首次 beforeInvoke 设置，uninit 时销档用）。 */
    private String conversationId;

    /**
     * 任务开始：解析快照、暂存、挂载 MCP 工具。
     *
     * @param ctx 回调上下文（inputs 为 InvokeInputs 时提取 conversationId）
     */
    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof InvokeInputs inputs)) {
            return;
        }
        if (conversationId == null) {
            conversationId = inputs.getConversationId();
        }
        DaRuntimeConfigRegistry.resolve(inputs.getConversationId())
                .ifPresent(snapshot -> {
                    ctx.getExtra().put(EXTRA_KEY, snapshot);
                    if (ctx.getAgent() != null) {
                        DaRuntimeMcpTools.ensureMounted(ctx.getAgent(), inputs.getConversationId(),
                                snapshot);
                    }
                });
    }

    /**
     * Agent 销毁：摘除 MCP 工具视图并销档注册表条目（防凭据长期驻留）。
     *
     * @param agent 被销毁的 Agent 实例
     */
    @Override
    public void uninit(BaseAgent agent) {
        DaRuntimeMcpTools.releaseAgent(agent);
        if (conversationId != null) {
            DaRuntimeConfigRegistry.unregister(conversationId);
            conversationId = null;
        }
        super.uninit(agent);
    }
}

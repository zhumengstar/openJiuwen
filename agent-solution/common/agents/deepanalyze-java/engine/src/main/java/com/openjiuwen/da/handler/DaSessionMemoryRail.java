/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.handler;

import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * 会话记忆注入 Rail：任务开始把本会话记忆写进当前执行 Agent 的系统提示词。
 *
 * <p>消费通道的投递半段（建档半段在 DaAgentHandler.beforeTask）：beforeInvoke 按
 * InvokeInputs.conversationId 从 {@link DaSessionMemoryRegistry} 回查记忆，对 init
 * 绑定的 Agent 提示词构建器先删后加会话记忆段落。注入必须落在回调当前 Agent 上——
 * per-Task 模式下执行体是工厂新建实例，Handler 绑定的单例只是模板从不执行；
 * 无记忆时段落移除，基线提示词逐字节不动、共享实例无跨任务残留。
 * afterInvoke 销档注册表条目（防泄漏与跨任务串味）。</p>
 *
 * <p>装配纪律同工具上下文 Rail：DaEngineConfiguration（单例路径）与
 * DaAgentFactory（per-Task 路径）都要挂载，每 Agent 实例新建本 Rail。
 * 并发安全边界：per-Task 模式（一实例一任务）下先删后加无竞态；单例模式
 * 多会话并发时共享 builder 存在跨会话串味窗口（与压缩 offload 段落注入
 * 同款既有先例），生产拓扑以 per-Task 为准。</p>
 *
 * @since 0.1.4
 */
public class DaSessionMemoryRail extends AgentRail {
    private static final String SESSION_MEMORY_SECTION = "session-memory";
    private static final int SESSION_MEMORY_PRIORITY = 50;
    private static final String MEMORY_HEADING_ZH = "## 会话记忆\n\n";
    private static final String MEMORY_HEADING_EN = "## Session Memory\n\n";
    private static final Pattern CJK_PATTERN = Pattern.compile("\\p{IsHan}");

    private SystemPromptBuilder promptBuilder;

    @Override
    public void init(BaseAgent agent) {
        super.init(agent);
        if (agent instanceof ReActAgent reactAgent) {
            promptBuilder = reactAgent.getSystemPromptBuilder();
        }
    }

    @Override
    public void uninit(BaseAgent agent) {
        promptBuilder = null;
        super.uninit(agent);
    }

    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        SystemPromptBuilder builder = promptBuilder;
        if (builder == null) {
            return;
        }
        builder.removeSection(SESSION_MEMORY_SECTION);
        if (ctx.getInputs() instanceof InvokeInputs inputs) {
            DaSessionMemoryRegistry.resolve(inputs.getConversationId())
                    .ifPresent(memory -> addMemorySection(builder, memory));
        }
    }

    @Override
    public void afterInvoke(AgentCallbackContext ctx) {
        if (ctx.getInputs() instanceof InvokeInputs inputs) {
            DaSessionMemoryRegistry.unregister(inputs.getConversationId());
        }
    }

    private static void addMemorySection(SystemPromptBuilder builder, String memory) {
        boolean isCjk = CJK_PATTERN.matcher(memory).find();
        String language = isCjk ? "cn" : "en";
        String heading = isCjk ? MEMORY_HEADING_ZH : MEMORY_HEADING_EN;
        builder.addSection(new PromptSection(SESSION_MEMORY_SECTION,
                Map.of(language, heading + memory), SESSION_MEMORY_PRIORITY));
    }
}

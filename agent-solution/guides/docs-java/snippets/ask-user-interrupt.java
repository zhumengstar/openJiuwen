/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.rail;

import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.harness.rails.interrupt.AskUserRail;
import com.openjiuwen.harness.tools.AskUserTool;

/**
 * 叠加片段：为 ReAct/BaseAgent 增加框架内建的结构化追问能力。
 *
 * <p>复制到目标工程的 agent 包并调整 package。此类只完成 core 语义层装配：
 * ToolCard 加入 AbilityManager，AskUserRail 加入 Agent 回调链。
 * runtime 层仍须把 {@link AskUserTool} 执行体注册到 Runner ResourceMgr。
 *
 * @since 2026-09-24
 */
public final class AskUserInterruptSupport {
    private AskUserInterruptSupport() {
    }

    /**
     * 缺省语言（中文）快捷装配。
     *
     * @param agent 目标 Agent
     * @return 语义层装配产物（工具执行体交给 runtime 层注册）
     */
    public static AskUserBinding attach(BaseAgent agent) {
        return attach(agent, "cn");
    }

    /**
     * 装配追问工具与拦截栏到 Agent。
     *
     * @param agent    目标 Agent
     * @param language 追问文案语言
     * @return 语义层装配产物（工具执行体交给 runtime 层注册）
     */
    public static AskUserBinding attach(BaseAgent agent, String language) {
        AskUserTool tool = new AskUserTool(language, agent.getCard().getId());
        agent.getAbilityManager().add(tool.getCard());
        agent.registerRail(new AskUserRail());
        return new AskUserBinding(tool, agent.getCard().getId());
    }

    /**
     * 语义层产物：交给 runtime 层注册工具执行体。
     *
     * @since 2026-09-24
     */
    public record AskUserBinding(AskUserTool tool, String agentId) {
    }
}

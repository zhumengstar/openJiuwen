/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.execution.local;

import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 适配本地 Skill 委派的父子中断标识。
 *
 * <p>原始请求上下文由使用方按需读取，本 Rail 不复制请求原文或 metadata。</p>
 *
 * @since 0.1.0
 */
public final class LocalDelegationRail extends AgentRail {
    @Override
    public int getPriority() {
        return 100;
    }

    @Override
    public void beforeInvoke(AgentCallbackContext context) {
        if (!(context.getInputs() instanceof InvokeInputs inputs)
                || !(inputs.getQuery() instanceof InteractiveInput original)
                || original.getRawInputs() != null) {
            return;
        }
        Map<String, Object> responses = new LinkedHashMap<>();
        original.getUserInputs().forEach((call, answer) -> {
            var decoded = LocalDelegationIds.incoming(call, answer);
            if (responses.putIfAbsent(decoded.getKey(), decoded.getValue()) != null) {
                throw new IllegalArgumentException("重复的本地委派恢复凭据");
            }
        });
        InteractiveInput resume = new InteractiveInput();
        resume.setUserInputs(responses);
        // 恢复输入只携带调用关联与回答，不再中转请求快照。
        inputs.setQuery(resume);
    }

    @Override
    public void afterInvoke(AgentCallbackContext context) {
        if (context.getInputs() instanceof InvokeInputs inputs && inputs.getResult() != null
                && inputs.getResult().get("state") instanceof List<?> outputs) {
            outputs.forEach(LocalDelegationIds::externalize);
        }
    }
}

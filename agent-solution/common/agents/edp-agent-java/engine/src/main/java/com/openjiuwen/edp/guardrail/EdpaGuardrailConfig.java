/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.guardrail;

import com.openjiuwen.agents.toolguardrail.config.ToolGuardrailConfig;
import com.openjiuwen.edp.config.ActRuleConfig;
import com.openjiuwen.service.adapters.agentcore.ext.guardrail.RuntimeGuardrailConfigFactory;
import com.openjiuwen.service.adapters.agentcore.ext.guardrail.RuntimeGuardrailProperties;

import java.util.List;

/**
 * 本 Agent 的护栏配置：分层护栏配置合并结果，加上 actrule.yaml 的允许调用工具清单作为白名单。
 *
 * <p>工具清单只在 actrule.yaml 声明一次。它不是完整的可调用工具集合——框架原生工具（技能加载 Rail
 * 带入的代码执行、技能列表等）不经这份清单注册，模型照样看得见。白名单闸门正是拦住这些工具的那一道，
 * 因此闸门必须拿到清单；而清单若在护栏配置里再写一份，两份一旦不一致就会出现"模型看得见、调用被闸门拒"。
 * 所以由本类把 actrule 的清单交给护栏，护栏配置里写白名单视为配置错误。</p>
 *
 * @since 2026-09-14
 */
public final class EdpaGuardrailConfig {
    private EdpaGuardrailConfig() {
    }

    /**
     * 组装护栏配置。
     *
     * @param properties 分层护栏配置的合并结果
     * @param actrule 合并后的行为治理配置；为 null 或未声明清单时白名单为空，闸门不拦
     * @return 护栏配置
     * @throws IllegalStateException 护栏配置里声明了白名单
     */
    public static ToolGuardrailConfig create(RuntimeGuardrailProperties properties, ActRuleConfig actrule) {
        if (!properties.getAllowedTools().isEmpty()) {
            throw new IllegalStateException("openjiuwen.service.guardrail.allowed-tools: must not be declared for "
                    + "this agent, the callable tools are declared once in actrule.yaml allowed_tools");
        }
        ToolGuardrailConfig layered = RuntimeGuardrailConfigFactory.create(properties);
        List<String> allowedTools = actrule == null || actrule.getAllowedTools() == null
                ? List.of() : actrule.getAllowedTools();
        return ToolGuardrailConfig.builder().enabled(layered.enabled()).defaults(layered.defaults())
                .tools(layered.tools()).rules(layered.rules()).fileGuard(layered.fileGuard())
                .allowedTools(allowedTools).build();
    }
}

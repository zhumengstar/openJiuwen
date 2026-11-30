/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.skill;

import com.moaagent.agent.skill.SkillOperation;

import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * 绑定 Skill 智能体的身份、资源位置、执行预算、操作和沙箱配置。
 *
 * @since 0.1.0
 */
@ConfigurationProperties("moa.skill-agent")
public record NativeSkillProperties(@DefaultValue("skill-agent") String agentId,
        @DefaultValue("skill-agent-workspace") String workspace, String root, String entry,
        @DefaultValue("100") int maxIterations, @DefaultValue("30") int scriptTimeoutSeconds,
        Map<String, SkillOperation> operations, @DefaultValue("default") String sandboxServerId,
        Map<String, Definition> definitions) {
    @ConstructorBinding
    public NativeSkillProperties {
        operations = operations == null ? Map.of() : Map.copyOf(operations);
        definitions = definitions == null ? Map.of() : Map.copyOf(definitions);
        if (maxIterations < 1 || maxIterations > 200 || scriptTimeoutSeconds < 1 || scriptTimeoutSeconds > 120) {
            throw new IllegalArgumentException("Skill 执行预算无效");
        }
        if (sandboxServerId == null || sandboxServerId.isBlank()) {
            throw new IllegalArgumentException("moa.skill-agent.sandbox-server-id 不能为空");
        }
        sandboxServerId = sandboxServerId.trim();
    }

    /**
     * effectiveDefinitions
     *
     * @return {@code Map<String,Definition>}
     */
    public Map<String, Definition> effectiveDefinitions() {
        if (!definitions.isEmpty()) {
            if (root != null && !root.isBlank() || entry != null && !entry.isBlank() || !operations.isEmpty()) {
                throw new IllegalArgumentException("Skill 单定义与 definitions 不可混用");
            }
            return definitions;
        }
        return Map.of(agentId, new Definition(root, entry, workspace, maxIterations, operations));
    }

    public record Definition(String root, String entry, @DefaultValue("skill-agent-workspace") String workspace,
            @DefaultValue("100") int maxIterations, Map<String, SkillOperation> operations) {
        public Definition {
            operations = operations == null ? Map.of() : Map.copyOf(operations);
            if (maxIterations < 1 || maxIterations > 200 || workspace == null || workspace.isBlank()) {
                throw new IllegalArgumentException("Skill 定义执行预算或工作目录无效");
            }
        }
    }
}

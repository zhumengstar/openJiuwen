/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import com.openjiuwen.agents.toolguardrail.config.FileGuardConfig;
import com.openjiuwen.agents.toolguardrail.config.RuleConfig;
import com.openjiuwen.agents.toolguardrail.config.ToolGuardrailConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Translates the bound Spring properties into the guardrail's own configuration model.
 *
 * <p>Two shapes on purpose: the properties are what a configuration author writes, the guardrail
 * model is what the guardrail reads. Keeping them apart lets either evolve without dragging the
 * other along, and it puts validation at a single point — the engine's own key names never appear
 * on this side at all, so there is nothing here to mistype into silence.</p>
 *
 * @since 0.1.1
 */
public final class RuntimeGuardrailConfigFactory {
    private RuntimeGuardrailConfigFactory() {
    }

    /**
     * Builds the guardrail configuration.
     *
     * @param properties bound properties
     * @return guardrail configuration
     * @throws IllegalArgumentException when a decision value is invalid or a rule is incomplete;
     *         the message names the configuration path
     * @since 0.1.1
     */
    public static ToolGuardrailConfig create(RuntimeGuardrailProperties properties) {
        return ToolGuardrailConfig.builder()
                .enabled(properties.isEnabled())
                .allowedTools(properties.getAllowedTools())
                .defaults(properties.getDefaults())
                .tools(properties.getTools())
                .rules(rulesOf(properties.getRules()))
                .fileGuard(fileGuardOf(properties.getFileGuard()))
                .build();
    }

    private static List<RuleConfig> rulesOf(Map<String, RuntimeGuardrailProperties.RuleProperties> rules) {
        List<RuleConfig> converted = new ArrayList<>(rules.size());
        rules.forEach((id, rule) -> converted.add(
                new RuleConfig(id, rule.getPattern(), rule.getAction(), rule.getTools())));
        return converted;
    }

    private static List<FileGuardConfig> fileGuardOf(
            Map<String, RuntimeGuardrailProperties.FileGuardProperties> fileGuard) {
        List<FileGuardConfig> converted = new ArrayList<>(fileGuard.size());
        fileGuard.forEach((label, entry) -> {
            if (entry.getPath() == null || entry.getPath().isBlank()) {
                throw new IllegalArgumentException("file-guard." + label + ".path: must not be blank"
                        + " (the map key is a label, the guarded path is this field)");
            }
            converted.add(new FileGuardConfig(entry.getPath(), entry.getRead(), entry.getWrite()));
        });
        return converted;
    }
}

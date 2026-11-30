/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.agent.prompt;

import java.nio.file.Path;
import java.util.List;

/** Non-secret, session-scoped values injected into the system prompt before each model call. */
public record RuntimePromptContext(
        String sessionId,
        String model,
        List<String> availableModels,
        String mode,
        String workMode,
        String language,
        String channel,
        Path projectDirectory,
        Path agentWorkspaceDirectory,
        Path configurationDirectory,
        Path skillsDirectory) {

    public RuntimePromptContext {
        sessionId = text(sessionId, "unknown");
        model = text(model, "unknown");
        availableModels = availableModels == null ? List.of() : availableModels.stream()
                .filter(value -> value != null && !value.isBlank()).map(String::strip).distinct().toList();
        mode = text(mode, "agent");
        workMode = text(workMode, "work");
        language = text(language, "zh-CN");
        channel = text(channel, "web");
        projectDirectory = normalize(projectDirectory);
        agentWorkspaceDirectory = normalize(agentWorkspaceDirectory);
        configurationDirectory = normalize(configurationDirectory);
        skillsDirectory = normalize(skillsDirectory);
    }

    private static String text(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    private static Path normalize(Path value) {
        return value == null ? Path.of(".").toAbsolutePath().normalize() : value.toAbsolutePath().normalize();
    }
}

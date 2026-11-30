/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.session;

/**
 * Parameters used when the AgentServer creates a browser conversation.
 *
 * @since 0.2.5
 */
public record SessionCreateRequest(
        String createToken,
        String channelId,
        String userId,
        String title,
        String mode,
        String workMode,
        String model,
        String projectId,
        String projectDir) {

    public SessionCreateRequest {
        createToken = text(createToken);
        channelId = defaultText(channelId, "web");
        userId = text(userId);
        title = text(title);
        mode = defaultText(mode, "agent");
        workMode = defaultText(workMode, "work");
        model = text(model);
        projectId = defaultText(projectId, "default");
        projectDir = text(projectDir);
    }

    private static String text(String value) {
        return value == null ? "" : value.strip();
    }

    private static String defaultText(String value, String fallback) {
        String normalized = text(value);
        return normalized.isEmpty() ? fallback : normalized;
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.model;

import java.util.Objects;

/**
 * Allowlisted business message exposed to task-count and workflow integrations.
 *
 * @param role business message role, limited to user or assistant
 * @param content non-blank business text
 *
 * @since 0.1.1
 */
public record ProjectedMessage(String role, String content) {
    /**
     * Validates the allowlisted role and business text.
     */
    public ProjectedMessage {
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(content, "content");
        if (!("user".equals(role) || "assistant".equals(role))) {
            throw new IllegalArgumentException("Projected message role must be user or assistant");
        }
        if (content.isBlank()) {
            throw new IllegalArgumentException("Projected message content must not be blank");
        }
    }
}

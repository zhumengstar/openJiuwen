/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub;

import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.exception.AgentExecutionException;

/**
 * Retryable failure used before a skill-dependent invocation is accepted.
 *
 * @since 2026-10-23
 */
public final class SkillsNotReadyException extends AgentExecutionException {
    /**
     * Stable error code mapped by hosted transports to a retryable skill cold-start failure.
     */
    public static final String CODE = "SKILLS_NOT_READY";

    /**
     * Builds the retryable SKILLS_NOT_READY failure with a fixed, credential-free message.
     */
    public SkillsNotReadyException() {
        super("SkillHub skills are not ready", new AgentFailureDescriptor(CODE, null, true), null);
    }
}

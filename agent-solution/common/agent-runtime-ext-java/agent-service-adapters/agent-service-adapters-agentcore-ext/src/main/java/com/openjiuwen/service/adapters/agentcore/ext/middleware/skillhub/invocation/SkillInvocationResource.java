/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

/**
 * Business execution resource acquired after directory usage and before the Agent's exclusive
 * permit.
 *
 * @since 2026-10-23
 */
@FunctionalInterface
public interface SkillInvocationResource {
    /**
     * Acquires the business execution resource for one invocation.
     *
     * @param actualAgent agent that will run the task
     * @param conversationId conversation the task belongs to
     * @return handle released when the invocation ends
     */
    AutoCloseable acquire(Object actualAgent, String conversationId);
}

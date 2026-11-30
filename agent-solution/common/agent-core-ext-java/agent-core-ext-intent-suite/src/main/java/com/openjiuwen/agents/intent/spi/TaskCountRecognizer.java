/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.spi;

import com.openjiuwen.agents.intent.exception.TaskCountRecognitionException;
import com.openjiuwen.agents.intent.model.TaskCountContext;
import com.openjiuwen.agents.intent.model.TaskCountDecision;

/**
 * Deployment-provided task counting. Implementations own their bounded I/O timeout.
 *
 * @since 0.1.1
 */
@FunctionalInterface
public interface TaskCountRecognizer {
    /**
     * Determines the number of business tasks in the supplied invocation context.
     *
     * @param context business input, message history and invocation metadata
     * @return task-count decision for the supplied business input
     * @throws TaskCountRecognitionException if the deployment provider cannot produce a decision
     */
    TaskCountDecision recognize(TaskCountContext context) throws TaskCountRecognitionException;
}

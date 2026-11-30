/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.hooks;

/**
 * Port used by {@link HookExecutor} to evaluate a prompt hook through the configured model backend.
 *
 * @since 0.2.5
 */
@FunctionalInterface
public interface PromptHookClient {
    /**
     * Evaluate a rendered hook prompt.
     *
     * @param prompt rendered prompt
     * @param modelName optional model override
     * @param timeoutSeconds request timeout
     * @return model response text
     * @throws Exception when the model request fails
     */
    String complete(String prompt, String modelName, long timeoutSeconds) throws Exception;
}

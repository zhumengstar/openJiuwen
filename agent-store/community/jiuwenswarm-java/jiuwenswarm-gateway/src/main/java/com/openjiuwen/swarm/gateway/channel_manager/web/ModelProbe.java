/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.web;

import com.openjiuwen.swarm.common.ModelConfiguration.ModelProfile;

/** Performs the minimal real model call used by the WebUI configuration test button. */
@FunctionalInterface
public interface ModelProbe {
    /** Validate that the supplied model can return a minimal response. */
    void validate(ModelProfile profile) throws Exception;

    /** @return the agent-core-backed production probe */
    static ModelProbe agentCore() {
        return new AgentCoreModelProbe();
    }
}

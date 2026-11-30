/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.web;

import com.openjiuwen.swarm.common.ModelConfiguration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Opt-in real-provider check; skipped unless a complete model is present in the environment or config. */
@Tag("system-test")
class AgentCoreModelProbeSystemTest {
    @Test
    void invokesConfiguredModel() throws Exception {
        assumeTrue(Boolean.getBoolean("jiuwenswarm.system-test"),
                "Enable with -Djiuwenswarm.system-test=true");
        var profile = ModelConfiguration.active();
        assumeTrue(profile.isPresent(), "No complete model configuration is available");
        new AgentCoreModelProbe().validate(profile.orElseThrow());
    }
}

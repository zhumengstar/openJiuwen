/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class BashToolSafetyTest {
    @AfterEach
    void reset() {
        BashToolSafety.resetInstalledFlag();
    }

    @Test
    void legacyCoreHookUsesTheProductionCommandClassifier() {
        BashToolSafety.installShellToolSafetyHooks();

        assertThat(BashToolSafety.preExecuteShellCommand("printf ok")).isNull();
        assertThat(BashToolSafety.preExecuteShellCommand("sudo apt-get install jq"))
                .contains("privilege escalation");
    }
}

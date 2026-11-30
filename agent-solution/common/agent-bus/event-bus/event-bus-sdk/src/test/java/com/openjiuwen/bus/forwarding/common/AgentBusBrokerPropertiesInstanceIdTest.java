/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Unit test for the {@link AgentBusBrokerProperties#instanceId()} component (multi-instance
 * attribution): absent/blank → a random 4-hex default generated per construction, an
 * explicitly configured value wins unchanged, and two defaults are distinct (per-process
 * identity).
 */
class AgentBusBrokerPropertiesInstanceIdTest {
    @Test
    void absentInstanceIdGeneratesRandomDefault() {
        AgentBusBrokerProperties props = new AgentBusBrokerProperties(
                null, null, null, 0, null, null, 0, 0, 0, null, 0, 0, null);

        assertThat(props.instanceId()).isNotBlank().hasSize(4).matches("[0-9a-f]{4}");
    }

    @Test
    void blankInstanceIdGeneratesRandomDefault() {
        AgentBusBrokerProperties props = new AgentBusBrokerProperties(
                null, null, null, 0, null, null, 0, 0, 0, null, 0, 0, "  ");

        assertThat(props.instanceId()).isNotBlank().hasSize(4).matches("[0-9a-f]{4}");
    }

    @Test
    void configuredInstanceIdWinsUnchanged() {
        AgentBusBrokerProperties props = new AgentBusBrokerProperties(
                null, null, null, 0, null, null, 0, 0, 0, null, 0, 0, "pod-7f2a");

        assertThat(props.instanceId()).isEqualTo("pod-7f2a");
    }

    @Test
    void twoDefaultsAreDistinctPerProcess() {
        AgentBusBrokerProperties first = new AgentBusBrokerProperties(
                null, null, null, 0, null, null, 0, 0, 0, null, 0, 0, null);
        AgentBusBrokerProperties second = new AgentBusBrokerProperties(
                null, null, null, 0, null, null, 0, 0, 0, null, 0, 0, null);

        assertThat(first.instanceId()).isNotEqualTo(second.instanceId());
    }
}

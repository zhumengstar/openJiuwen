/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for the v2 instance-identity derivation (FEAT-048 L2 §3.3).
 *
 * @since 0.1.0 (2026)
 */
class InstanceIdDeriverTest {
    @Test
    void derives_stable_i_prefixed_16_hex_id() {
        String first = InstanceIdDeriver.derive("tenant-A", "agent-1", "10.0.0.1", 8080);
        String second = InstanceIdDeriver.derive("tenant-A", "agent-1", "10.0.0.1", 8080);

        assertThat(first).startsWith("i-").hasSize(18).matches("i-[0-9a-f]{16}");
        assertThat(second).isEqualTo(first);
    }

    @Test
    void every_identity_axis_participates_in_the_hash() {
        String base = InstanceIdDeriver.derive("tenant-A", "agent-1", "10.0.0.1", 8080);

        assertThat(InstanceIdDeriver.derive("tenant-B", "agent-1", "10.0.0.1", 8080)).isNotEqualTo(base);
        assertThat(InstanceIdDeriver.derive("tenant-A", "agent-2", "10.0.0.1", 8080)).isNotEqualTo(base);
        assertThat(InstanceIdDeriver.derive("tenant-A", "agent-1", "10.0.0.2", 8080)).isNotEqualTo(base);
        assertThat(InstanceIdDeriver.derive("tenant-A", "agent-1", "10.0.0.1", 8081)).isNotEqualTo(base);
    }

    @Test
    void salt_changes_the_derivation_for_collision_reassignment() {
        String base = InstanceIdDeriver.derive("tenant-A", "agent-1", "10.0.0.1", 8080);

        assertThat(InstanceIdDeriver.derive("tenant-A", "agent-1", "10.0.0.1", 8080, "1")).isNotEqualTo(base);
        assertThat(InstanceIdDeriver.derive("tenant-A", "agent-1", "10.0.0.1", 8080, ""))
                .isEqualTo(base);
    }
}

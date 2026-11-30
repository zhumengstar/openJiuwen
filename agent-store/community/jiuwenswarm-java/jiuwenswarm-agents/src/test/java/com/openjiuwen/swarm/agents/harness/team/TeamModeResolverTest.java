/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

class TeamModeResolverTest {
    @Test
    void derivesDefaultForDynamicAndAvatarOnlyRosters() {
        assertThat(TeamModeResolver.resolve(Map.of())).isEqualTo("default");
        assertThat(TeamModeResolver.resolve(Map.of("predefined_members", List.of(
                Map.of("member_name", "reviewer", "role_type", "human_agent"),
                Map.of("member_name", "remote", "role_type", "bridge_agent")))))
                .isEqualTo("default");
    }

    @Test
    void derivesHybridForOrdinaryPredefinedMembers() {
        assertThat(TeamModeResolver.resolve(Map.of("predefined_members", List.of(
                Map.of("member_name", "researcher", "role_type", "teammate")))))
                .isEqualTo("hybrid");
    }

    @Test
    void explicitPredefinedModeLocksRosterAndInvalidModeFails() {
        assertThat(TeamModeResolver.resolve(Map.of(
                "team_mode", "predefined", "predefined_members", List.of())))
                .isEqualTo("predefined");
        assertThatThrownBy(() -> TeamModeResolver.resolve(Map.of("team_mode", "unknown")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("unsupported team_mode");
    }
}

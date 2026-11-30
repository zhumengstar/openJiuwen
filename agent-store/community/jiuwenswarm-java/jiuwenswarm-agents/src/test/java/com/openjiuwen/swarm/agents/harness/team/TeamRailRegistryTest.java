/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

class TeamRailRegistryTest {
    private static final String SESSION_ID = "team-session-registry-test";
    private final TeamRailRegistry registry = TeamRailRegistry.getInstance();

    @AfterEach
    void clearRegistry() {
        registry.clearSession(SESSION_ID);
    }

    @Test
    void registersLeaderMemberAndLiveRailsThenClearsSession() {
        Object leader = new Object();
        Object member = new Object();
        Object skillRail = new Object();
        Object createRail = new Object();
        Object memberRail = new Object();

        var leaderContext = registry.createMountContext(leader, "leader", "web", "en",
                "leader", "model", "/team", "/project", "/skills", "alpha", Map.of(), null);
        var memberContext = registry.createMountContext(member, "teammate", null, null,
                "member", null, "/team", "/project", "/skills", "alpha", Map.of(), null);

        registry.registerTeamRailContext(SESSION_ID, leaderContext);
        registry.registerTeamMemberRailContext(SESSION_ID, memberContext);
        registry.registerTeamMemberRailContext(SESSION_ID, memberContext);
        registry.registerTeamLiveRail(SESSION_ID, leader, skillRail);
        registry.registerTeamLiveRail(SESSION_ID, leader, skillRail);
        registry.registerTeamSkillRail(SESSION_ID, skillRail);
        registry.registerTeamSkillCreateRail(SESSION_ID, createRail);
        registry.registerTeamMemberSkillEvolutionRail(SESSION_ID, memberRail);
        registry.registerTeamMemberSkillEvolutionRail(SESSION_ID, memberRail);
        registry.markTeamEvolutionWatcherDeferred(SESSION_ID);

        assertThat(registry.getTeamRailContext(SESSION_ID)).isSameAs(leaderContext);
        assertThat(leaderContext.runtime().getChannel()).isEqualTo("web");
        assertThat(memberContext.runtime().getChannel()).isEqualTo("default");
        assertThat(registry.consumeTeamEvolutionWatcherDeferred(SESSION_ID)).isTrue();
        assertThat(registry.consumeTeamEvolutionWatcherDeferred(SESSION_ID)).isFalse();

        registry.clearSession(SESSION_ID);
        assertThat(registry.getTeamRailContext(SESSION_ID)).isNull();
    }

    @Test
    void rejectsBlankSessionAndMissingAgent() {
        assertThatThrownBy(() -> registry.getTeamRailContext(" "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> registry.createMountContext(null, "leader", "web", "en",
                "leader", "model", "/team", "/project", "/skills", "alpha", Map.of(), null))
                .isInstanceOf(NullPointerException.class);
    }
}

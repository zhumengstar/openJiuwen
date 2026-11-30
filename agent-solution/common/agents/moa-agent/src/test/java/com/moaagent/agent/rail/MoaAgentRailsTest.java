/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.rail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.singleagent.rail.AgentRail;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

/**
 * 验证 MoaAgentRails 的行为与回归场景。
 *
 * @since 0.1.0
 */
class MoaAgentRailsTest {
    @Test
    void preservesBuiltInsAndOnlyAddsRailsForSelectedRole() {
        AgentRail builtIn = new AgentRail() { };
        AgentRail main = new AgentRail() { };
        AgentRail skill = new AgentRail() { };
        List<AgentRail> builtIns = List.of(builtIn);
        List<MoaAgentRailProvider> providers = List.of(
                role -> role == MoaAgentRailProvider.Role.MAIN ? List.of(main) : List.of(),
                role -> role == MoaAgentRailProvider.Role.SKILL ? List.of(skill) : List.of());

        assertThat(MoaAgentRails.assemble(MoaAgentRailProvider.Role.MAIN, builtIns, providers))
                .containsExactly(builtIn, main);
        assertThat(MoaAgentRails.assemble(MoaAgentRailProvider.Role.SKILL, builtIns, providers))
                .containsExactly(builtIn, skill);
        assertThat(MoaAgentRails.assemble(MoaAgentRailProvider.Role.MAIN, builtIns, List.of()))
                .containsExactly(builtIn);
        assertThat(builtIns).containsExactly(builtIn);
    }

    @Test
    void rejectsInvalidExtensionsAndPropagatesProviderFailure() {
        AgentRail shared = new AgentRail() { };
        List<MoaAgentRailProvider> invalid = List.of(role -> null,
                role -> Arrays.asList(shared, null), role -> List.of(shared, shared));
        for (MoaAgentRailProvider provider : invalid) {
            assertThatThrownBy(() -> MoaAgentRails.assemble(MoaAgentRailProvider.Role.MAIN,
                    List.of(), List.of(provider))).isInstanceOfAny(NullPointerException.class,
                            IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> MoaAgentRails.assemble(MoaAgentRailProvider.Role.MAIN, List.of(shared),
                List.of(role -> List.of(shared)))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MoaAgentRails.assemble(MoaAgentRailProvider.Role.SKILL, List.of(),
                List.of(role -> List.of(shared), role -> List.of(shared))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MoaAgentRails.assemble(MoaAgentRailProvider.Role.MAIN, List.of(),
                List.of(role -> {
                    throw new IllegalStateException("provider unavailable");
                })))
                .isInstanceOf(IllegalStateException.class).hasMessage("provider unavailable");
    }
}

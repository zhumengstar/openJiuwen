/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

import com.moaagent.agent.interaction.narration.NarrationOutput;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.rail.MoaAgentRailProvider;
import com.moaagent.agent.routing.context.DefaultModelContextContributor;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 验证 NativeSkillAgentRail 的行为与回归场景。
 *
 * @since 0.1.0
 */
class NativeSkillAgentRailTest {
    @TempDir
    Path root;

    @Test
    void skillRecreationCreatesFreshRails() throws Exception {
        Files.createDirectories(root.resolve("entry"));
        Files.writeString(root.resolve("entry/SKILL.md"), "---\nname: entry\n---\nentry");
        var assets = new SkillAssets(root.toString(), "entry");
        var settings = new NativeSkillAgent.Settings("same-skill-execution", root.resolve("workspace").toString(), 10);
        var calls = new ArrayList<MoaAgentRailProvider.Role>();
        MoaAgentRailProvider provider = role -> {
            calls.add(role);
            return List.of(new AgentRail() { });
        };
        var services = new NativeSkillAgent.ExecutionServices(mock(SkillScriptRunner.class),
                ProgressNarrationCoordinator.disabled(), NarrationOutput.sessionStream(), List.of(),
                new DefaultModelContextContributor(), List.of(provider));
        List<DeepAgentConfig> configs = new ArrayList<>();
        try (var factory = mockStatic(HarnessFactory.class)) {
            factory.when(() -> HarnessFactory.createDeepAgent(any(), any(), any())).thenAnswer(invocation -> {
                configs.add(invocation.getArgument(1));
                return mock(DeepAgent.class);
            });
            for (int invocation = 0; invocation < 2; invocation++) {
                NativeSkillAgent.create(settings, mock(Model.class), assets, Map.of(), services);
            }
            NativeSkillAgent.create(settings, mock(Model.class), assets, Map.of(), mock(SkillScriptRunner.class));
        }
        assertThat(calls).containsExactly(MoaAgentRailProvider.Role.SKILL, MoaAgentRailProvider.Role.SKILL);
        assertThat(configs).hasSize(3);
        assertThat(configs.get(0).getRails()).hasSize(8);
        assertThat(configs.get(1).getRails()).hasSize(8);
        assertThat(configs.get(2).getRails()).hasSize(7);
        assertThat(configs.get(0).getRails().get(0)).isInstanceOf(SkillBoundaryRail.class);
        assertThat(configs.get(0).getRails().get(3)).isInstanceOf(SkillActionRail.class);
        assertThat(configs.get(0).getRails().get(7)).isNotSameAs(configs.get(1).getRails().get(7));
    }
}

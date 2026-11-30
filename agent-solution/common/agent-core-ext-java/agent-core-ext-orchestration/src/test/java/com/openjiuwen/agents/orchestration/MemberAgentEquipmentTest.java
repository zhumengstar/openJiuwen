/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * MemberAgentEquipment: registered tools are mounted, unknown ids skipped, prompt and iteration limit applied.
 */
class MemberAgentEquipmentTest {
    private static final String TOOL_ID = "member_equip_probe_tool";

    @AfterEach
    void cleanUp() {
        Runner.resourceMgr().removeTool(TOOL_ID);
    }

    @Test
    void equipMountsRegisteredToolsAndAppliesPrompt() {
        Runner.resourceMgr().addTool(new ProbeTool(), null);
        ReActAgent agent = new ReActAgent(AgentCard.builder().name("member-equip-test").build());

        List<String> mounted = MemberAgentEquipment.equip(agent, "You are a careful verifier.",
                List.of(TOOL_ID, "no_such_member_tool"), 6, null);

        assertThat(mounted).containsExactly(TOOL_ID);
        assertThat(agent.getAbilityManager().get(TOOL_ID)).isPresent();
        assertThat(agent.getConfig()).isInstanceOfSatisfying(ReActAgentConfig.class, config -> {
            assertThat(config.getPromptTemplate()).containsExactly(
                    Map.of("role", "system", "content", "You are a careful verifier."));
            assertThat(config.getMaxIterations()).isEqualTo(6);
        });
    }

    @Test
    void equipNoToolsNoPromptLeavesAgentBare() {
        ReActAgent agent = new ReActAgent(AgentCard.builder().name("member-equip-bare").build());

        assertThat(MemberAgentEquipment.equip(agent, "", List.of(), 0, null)).isEmpty();
        assertThat(agent.getAbilityManager().getTools()).isEmpty();
    }

    @Test
    void cancelledCallerStopsMemberBeforeModelCall() {
        ReActAgent agent = new ReActAgent(AgentCard.builder().name("member-equip-cancel").build());
        MemberAgentEquipment.equip(agent, "", List.of(), 2, () -> true);

        Object result = agent.invoke(Map.of("query", "q", "conversation_id", "member-equip-cancel-1"), null);

        assertThat(result).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("output", com.openjiuwen.agents.reactrails.toolkit.CancellationRail.CANCELLED_OUTPUT);
    }

    private static final class ProbeTool extends Tool {
        ProbeTool() {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID).description("probe")
                    .inputParams(Map.of("type", "object", "properties", Map.of())).build());
        }

        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            return "ok";
        }

        @Override
        public Iterator<Object> stream(final Map<String, Object> args, final Map<String, Object> kwargs) {
            return List.<Object>of("ok").iterator();
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.code.rails;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentCallbackEvent;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.AgentMode;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

class CodeAgentModeRailTest {
    @Test
    void productionCallbackBlocksSwitchModeFromLeavingPlanMode() {
        DeepAgent agent = new DeepAgent();
        agent.setMode(AgentMode.PLAN);
        CodeAgentModeRail rail = new CodeAgentModeRail();
        rail.init(agent);
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolName("switch_mode");
        inputs.setToolArgs(Map.of("mode", "normal"));
        AgentCallbackContext context = AgentCallbackContext.builder()
                .inputs(inputs)
                .extra(new LinkedHashMap<>(Map.of("mode", AgentMode.PLAN.value())))
                .build();

        rail.getCallbacks().get(AgentCallbackEvent.BEFORE_TOOL_CALL).handle(context)
                .toCompletableFuture().join();

        assertThat(context.getExtra()).containsEntry("_skip_tool", true)
                .containsEntry("rejected", true);
        assertThat(inputs.getToolResult()).asString().contains("exit_plan_mode");
        rail.uninit(agent);
    }
}

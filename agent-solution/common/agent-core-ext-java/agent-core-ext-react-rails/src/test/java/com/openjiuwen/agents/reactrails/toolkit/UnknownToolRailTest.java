/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import static com.openjiuwen.agents.reactrails.toolkit.ToolCallContexts.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * UnknownToolRail: unknown names become tool errors; mounted-only mode ignores tools registered for others.
 */
class UnknownToolRailTest {
    private static final String GLOBAL_TOOL = "unknown_rail_global_tool";

    @AfterEach
    void cleanUp() {
        Runner.resourceMgr().removeTool(GLOBAL_TOOL);
    }

    @Test
    void unknownNameSkippedWithToolError() {
        AgentCallbackContext ctx = toolCall(agent(), null, "think", null);

        new UnknownToolRail().beforeToolCall(ctx);

        assertThat(ctx.getExtra()).containsEntry(UnknownToolRail.SKIP_TOOL_KEY, true);
        assertThat(ctx.getInputs()).isInstanceOfSatisfying(ToolCallInputs.class,
                inputs -> assertThat(String.valueOf(inputs.getToolResult())).startsWith("Unknown tool: think."));
    }

    @Test
    void globallyRegisteredToolKnownByDefaultButNotInMountedOnlyMode() {
        Runner.resourceMgr().addTool(new GlobalTool(), null);
        AgentCallbackContext lenient = toolCall(agent(), null, GLOBAL_TOOL, null);
        AgentCallbackContext strict = toolCall(agent(), null, GLOBAL_TOOL, null);

        new UnknownToolRail().beforeToolCall(lenient);
        new UnknownToolRail(true).beforeToolCall(strict);

        assertThat(lenient.getExtra()).doesNotContainKey(UnknownToolRail.SKIP_TOOL_KEY);
        assertThat(strict.getExtra()).containsEntry(UnknownToolRail.SKIP_TOOL_KEY, true);
    }

    private static ReActAgent agent() {
        return new ReActAgent(AgentCard.builder().name("unknown-rail-test").build());
    }

    private static final class GlobalTool extends Tool {
        GlobalTool() {
            super(ToolCard.builder().id(GLOBAL_TOOL).name(GLOBAL_TOOL).description("global")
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

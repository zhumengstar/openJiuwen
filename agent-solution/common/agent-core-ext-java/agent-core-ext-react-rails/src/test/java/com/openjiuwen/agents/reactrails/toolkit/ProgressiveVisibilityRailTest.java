/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import static com.openjiuwen.agents.reactrails.toolkit.ToolCallContexts.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ProgressiveVisibilityRail: the model sees baseline plus loaded tools; unloaded mounted tools are refused.
 */
class ProgressiveVisibilityRailTest {
    private static final String KEY = "__progressive_visible_tool_names__";

    private final ProgressiveVisibilityRail rail =
            new ProgressiveVisibilityRail(Set.of("search_tools", "load_tools", "read_file"), KEY, "load_tools");

    @Test
    void modelSeesBaselineAndLoadedToolsOnly() {
        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setTools(new ArrayList<>(List.of(tool("read_file"), tool("pubchem_query"), tool("run_sql"),
                tool("search_tools"), tool("load_tools"))));
        StateSession session = new StateSession(Map.of(KEY, List.of("run_sql")));
        AgentCallbackContext ctx = AgentCallbackContext.builder().inputs(inputs).session(session)
                .extra(new HashMap<>()).build();

        rail.beforeModelCall(ctx);

        assertThat(inputs.getTools()).extracting(ProgressiveVisibilityRailTest::nameOf)
                .containsExactly("read_file", "run_sql", "search_tools", "load_tools");
        assertThat(session.getState(ProgressiveVisibilityRail.CANDIDATES_KEY)).isEqualTo(
                List.of("read_file", "pubchem_query", "run_sql", "search_tools", "load_tools"));
    }

    @Test
    void unloadedMountedToolRefusedLoadedAndUnknownPass() {
        ReActAgent agent = new ReActAgent(AgentCard.builder().name("progressive-rail-test").build());
        agent.getAbilityManager().add(card("pubchem_query"));
        agent.getAbilityManager().add(card("run_sql"));
        StateSession session = new StateSession(Map.of(KEY, List.of("run_sql")));
        AgentCallbackContext unloaded = toolCall(agent, session, "pubchem_query", null);
        AgentCallbackContext loaded = toolCall(agent, session, "run_sql", null);
        AgentCallbackContext unknown = toolCall(agent, session, "fax_sender", null);

        rail.beforeToolCall(unloaded);
        rail.beforeToolCall(loaded);
        rail.beforeToolCall(unknown);

        assertThat(unloaded.getExtra()).containsEntry(UnknownToolRail.SKIP_TOOL_KEY, true);
        assertThat(String.valueOf(toolInputs(unloaded).getToolResult()))
                .contains("pubchem_query is not loaded").contains("load_tools");
        assertThat(loaded.getExtra()).doesNotContainKey(UnknownToolRail.SKIP_TOOL_KEY);
        assertThat(unknown.getExtra()).doesNotContainKey(UnknownToolRail.SKIP_TOOL_KEY);
    }

    private static ToolInfo tool(final String name) {
        ToolInfo info = ToolInfo.builder().build();
        info.setName(name);
        return info;
    }

    private static ToolCard card(final String name) {
        return ToolCard.builder().id(name).name(name).description(name)
                .inputParams(Map.of("type", "object", "properties", Map.of())).build();
    }

    private static String nameOf(final Object item) {
        assertThat(item).isInstanceOf(ToolInfo.class);
        return item instanceof ToolInfo info ? info.getName() : "";
    }

    private static ToolCallInputs toolInputs(final AgentCallbackContext ctx) {
        assertThat(ctx.getInputs()).isInstanceOf(ToolCallInputs.class);
        return ctx.getInputs() instanceof ToolCallInputs inputs ? inputs : new ToolCallInputs();
    }

    private static final class StateSession implements AgentSessionApi {
        private final Map<String, Object> state = new HashMap<>();

        StateSession(final Map<String, Object> initial) {
            state.putAll(initial);
        }

        @Override
        public String getSessionId() {
            return "progressive-rail-session";
        }

        @Override
        public Object getState(final String key) {
            return state.get(key);
        }

        @Override
        public void updateState(final Map<String, Object> values) {
            state.putAll(values);
        }

        @Override
        public void writeStream(final Object data) {
        }

        @Override
        public Iterator<Object> streamIterator() {
            return List.of().iterator();
        }
    }
}

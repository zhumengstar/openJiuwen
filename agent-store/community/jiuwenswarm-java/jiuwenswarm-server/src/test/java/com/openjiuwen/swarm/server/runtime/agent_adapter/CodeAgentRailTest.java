/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.openjiuwen.core.foundation.tool.ToolCard;

/**
 * Compatibility tests for the pure-function helpers in
 * {@link CodeAgentRail}, mirroring the constants + filter + tool-card
 * helpers in Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/code_agent_rail.py}.
 */
class CodeAgentRailTest {

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void disallowedForSubagentsMatchesPython() {
            assertThat(CodeAgentRail.DISALLOWED_FOR_SUBAGENTS)
                    .containsExactlyInAnyOrder("Agent", "task", "enter_plan_mode",
                            "exit_plan_mode", "ask_user_question", "task_stop", "switch_mode");
        }

        @Test
        void toolGroupsContainCoreSearchAndAdvanced() {
            assertThat(CodeAgentRail.TOOL_GROUPS).containsKey("核心");
            assertThat(CodeAgentRail.TOOL_GROUPS).containsKey("搜索");
            assertThat(CodeAgentRail.TOOL_GROUPS).containsKey("代码智能");
            assertThat(CodeAgentRail.TOOL_GROUPS).containsKey("高级");
            assertThat(CodeAgentRail.TOOL_GROUPS).containsKey("可视化");
        }

        @Test
        void toolGroupsAreUnmodifiable() {
            assertThatThrownBy(() -> CodeAgentRail.TOOL_GROUPS.put("hack", List.of()))
                    .isInstanceOf(UnsupportedOperationException.class);
        }

        @Test
        void displayToInternalHasReadWriteEdit() {
            assertThat(CodeAgentRail.DISPLAY_TO_INTERNAL)
                    .containsEntry("Read", "read_file")
                    .containsEntry("Write", "write_file")
                    .containsEntry("Edit", "edit_file")
                    .containsEntry("Bash", "bash");
        }

        @Test
        void displayToInternalIsUnmodifiable() {
            assertThatThrownBy(() -> CodeAgentRail.DISPLAY_TO_INTERNAL.put("hack", "x"))
                    .isInstanceOf(UnsupportedOperationException.class);
        }

        @Test
        void subAgentsDirConstant() {
            assertThat(CodeAgentRail.SUB_AGENTS_DIR).isEqualTo("sub_agents");
        }
    }

    @Nested
    @DisplayName("buildDisplayToInternalMapping")
    class BuildMapping {

        @Test
        void returnsTheConstant() {
            assertThat(CodeAgentRail.buildDisplayToInternalMapping())
                    .isSameAs(CodeAgentRail.DISPLAY_TO_INTERNAL);
        }
    }

    @Nested
    @DisplayName("filterToolCards")
    class FilterToolCards {

        @Test
        void wildcardKeepsAll() {
            List<ToolCard> all = new ArrayList<>();
            all.add(tool("Read"));
            all.add(tool("Bash"));
            List<ToolCard> result = CodeAgentRail.filterToolCards(all, List.of("*"), null);
            assertThat(result).containsExactlyElementsOf(all);
        }

        @Test
        void specificNamesMatchDisplayNames() {
            List<ToolCard> all = List.of(tool("Read"), tool("Bash"), tool("Grep"));
            List<ToolCard> result = CodeAgentRail.filterToolCards(all, List.of("Read", "Grep"), null);
            assertThat(result).extracting(ToolCard::getName).containsExactlyInAnyOrder("Read", "Grep");
        }

        @Test
        void specificNamesMatchInternalNames() {
            List<ToolCard> all = List.of(tool("read_file"), tool("bash"));
            List<ToolCard> result = CodeAgentRail.filterToolCards(all, List.of("read_file"), null);
            assertThat(result).extracting(ToolCard::getName).containsExactly("read_file");
        }

        @Test
        void disallowedFiltersOutByDisplayName() {
            List<ToolCard> all = List.of(tool("Read"), tool("Bash"));
            List<ToolCard> result = CodeAgentRail.filterToolCards(all, List.of("*"), List.of("Bash"));
            assertThat(result).extracting(ToolCard::getName).containsExactly("Read");
        }

        @Test
        void disallowedFiltersOutByInternalName() {
            List<ToolCard> all = List.of(tool("read_file"), tool("bash"));
            List<ToolCard> result = CodeAgentRail.filterToolCards(all, List.of("*"), List.of("bash"));
            assertThat(result).extracting(ToolCard::getName).containsExactly("read_file");
        }

        @Test
        void emptyDisallowedReturnsAll() {
            List<ToolCard> all = List.of(tool("Read"), tool("Bash"));
            assertThat(CodeAgentRail.filterToolCards(all, List.of("*"), List.of()))
                    .hasSize(2);
        }

        @Test
        void nullDisallowedReturnsAll() {
            List<ToolCard> all = List.of(tool("Read"));
            assertThat(CodeAgentRail.filterToolCards(all, List.of("*"), null))
                    .hasSize(1);
        }
    }

    @Nested
    @DisplayName("buildAgentToolCard")
    class BuildAgentToolCard {

        @Test
        void emptyAgentsShowsHeader() {
            ToolCard card = CodeAgentRail.buildAgentToolCard(List.of(), null);
            assertThat(card.getName()).isEqualTo("Agent");
            assertThat(card.getDescription()).contains("Available custom agents (created via /agents):");
        }

        @Test
        void agentsAreListedInDescription() {
            CodeAgentRail.AgentDefinition def = new CodeAgentRail.AgentDefinition(
                    "reviewer", "review code", "use when reviewing",
                    List.of("Read", "Bash"));
            ToolCard card = CodeAgentRail.buildAgentToolCard(List.of(def), null);
            assertThat(card.getDescription())
                    .contains("reviewer: use when reviewing (Tools: Read, Bash)");
        }

        @Test
        void toolsStarWhenNone() {
            CodeAgentRail.AgentDefinition def = new CodeAgentRail.AgentDefinition(
                    "scout", "explore", "exploration",
                    null);
            ToolCard card = CodeAgentRail.buildAgentToolCard(List.of(def), null);
            assertThat(card.getDescription()).contains("(Tools: *)");
        }

        @Test
        void inputParamsRequireSubagentType() {
            ToolCard card = CodeAgentRail.buildAgentToolCard(List.of(), null);
            @SuppressWarnings("unchecked")
            Map<String, Object> inputParams = (Map<String, Object>) card.getInputParams();
            assertThat(inputParams).containsKey("required");
            @SuppressWarnings("unchecked")
            List<String> required = (List<String>) inputParams.get("required");
            assertThat(required).contains("subagent_type");
        }

        @Test
        void customAgentIdAppearsInToolId() {
            ToolCard card = CodeAgentRail.buildAgentToolCard(List.of(), "myagent");
            assertThat(card.getId()).isEqualTo("agent_tool_myagent");
        }

        @Test
        void randomAgentIdWhenNotProvided() {
            ToolCard card1 = CodeAgentRail.buildAgentToolCard(List.of(), null);
            ToolCard card2 = CodeAgentRail.buildAgentToolCard(List.of(), null);
            assertThat(card1.getId()).startsWith("agent_tool_");
            assertThat(card2.getId()).startsWith("agent_tool_");
            assertThat(card1.getId()).isNotEqualTo(card2.getId());
        }
    }

    @Nested
    @DisplayName("AgentDefinition record")
    class AgentDefinitionRecord {

        @Test
        void nullToolsBecomeEmptyList() {
            CodeAgentRail.AgentDefinition def = new CodeAgentRail.AgentDefinition(
                    "x", "d", "w", null);
            assertThat(def.getTools()).isEmpty();
        }

        @Test
        void accessorsReturnConstructorValues() {
            CodeAgentRail.AgentDefinition def = new CodeAgentRail.AgentDefinition(
                    "n", "d", "w", List.of("Read"));
            assertThat(def.getName()).isEqualTo("n");
            assertThat(def.getDescription()).isEqualTo("d");
            assertThat(def.getWhenToUse()).isEqualTo("w");
            assertThat(def.getTools()).containsExactly("Read");
        }
    }

    private static ToolCard tool(String name) {
        return ToolCard.builder()
                .id("card_" + name)
                .name(name)
                .description("test " + name)
                .build();
    }
}

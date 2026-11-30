/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.harness.subagents.SubAgentConfig;
import com.openjiuwen.swarm.agents.tools.ManagedCommandRuntime;
import com.openjiuwen.swarm.agents.tools.SwarmToolRuntimeBindings;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskQuery;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskUpdate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

class CodeAgentComponentsTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void assemblesProjectScopedRailsToolsAndSubagents() throws Exception {
        Path project = Files.createDirectories(temporaryDirectory.resolve("project"));
        try (CodeAgentComponents components = new CodeAgentComponents(project, SwarmToolRuntimeBindings.none())) {
            assertThat(components.rails()).extracting(value -> value.getClass().getSimpleName())
                    .contains("LspRail", "ProjectMemoryRail", "CodingMemoryRail", "CodeAgentModeRail",
                            "CodeTaskPlanningRail", "PlanApprovalInterruptRail", "ContextProcessorRail",
                            "SubagentRail");
            assertThat(components.tools()).filteredOn(Tool.class::isInstance)
                    .map(Tool.class::cast).extracting(tool -> tool.getCard().getName())
                    .contains("list_files", "read_file", "write_file", "enter_worktree", "exit_worktree",
                            "send_file_to_user");
            assertThat(components.subagents()).filteredOn(SubAgentConfig.class::isInstance)
                    .map(SubAgentConfig.class::cast).extracting(config -> config.getAgentCard().getName())
                    .contains("explore_agent", "plan_agent");
        }
    }

    @Test
    void honorsCodeProfileAndKeepsCommandFileAndTeamToolsVisible() throws Exception {
        Path project = Files.createDirectories(temporaryDirectory.resolve("cluster-project"));
        Map<String, Object> config = Map.of(
                "modes", Map.of("code", Map.of(
                        "memory", Map.of("enabled", false),
                        "rails", List.of(),
                        "tools", List.of())),
                "react", Map.of("subagents", Map.of()));
        TeamToolRuntime teamRuntime = inertTeamRuntime();
        try (ManagedCommandRuntime commands = new ManagedCommandRuntime(project, Map.of("PATH", "/usr/bin:/bin"));
                CodeAgentComponents components = new CodeAgentComponents(project,
                        new SwarmToolRuntimeBindings(null, null, null, "leader", null,
                                teamRuntime, commands), config)) {
            assertThat(components.rails()).extracting(value -> value.getClass().getSimpleName())
                    .contains("CodeAgentModeRail", "CodeTaskPlanningRail")
                    .doesNotContain("ProjectMemoryRail", "CodingMemoryRail");
            assertThat(components.tools()).filteredOn(Tool.class::isInstance)
                    .map(Tool.class::cast).extracting(tool -> tool.getCard().getName())
                    .contains("list_files", "read_file", "write_file", "bash", "process_status",
                            "process_stop", "build_team", "spawn_teammate", "create_task",
                            "list_members", "send_message")
                    .doesNotContain("web_free_search", "web_fetch_webpage", "todo_create",
                            "enter_worktree", "exit_worktree");
        }
    }

    private static TeamToolRuntime inertTeamRuntime() {
        return new TeamToolRuntime() {
            @Override
            public Map<String, Object> createTasks(String executionSessionId, List<TaskDraft> tasks) {
                return Map.of();
            }

            @Override
            public Map<String, Object> viewTasks(String executionSessionId, TaskQuery query) {
                return Map.of();
            }

            @Override
            public Map<String, Object> updateTask(String executionSessionId, TaskUpdate update) {
                return Map.of();
            }

            @Override
            public Map<String, Object> listMembers(String executionSessionId) {
                return Map.of();
            }
        };
    }
}

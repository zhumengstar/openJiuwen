/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team.rails;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.swarm.agents.harness.team.TeamModelPromptContext;
import com.openjiuwen.swarm.agents.harness.team.TeamModelPromptContextRegistry;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamPermissionScope;
import com.openjiuwen.swarm.agents.swarm.providers.MemberRails;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

class TeamModelPromptRailTest {
    @Test
    void updatesTheOwningReactAgentPromptUsedForTheProductionModelRequest() {
        ReActAgent agent = new ReActAgent(new AgentCard("team-prompt-test", "test", "test"));
        SystemPromptBuilder promptBuilder = agent.getSystemPromptBuilder();
        promptBuilder.setLanguage("en");
        ModelCallInputs inputs = ModelCallInputs.builder().messages(new ArrayList<>()).build();
        AgentCallbackContext callback = AgentCallbackContext.builder().agent(agent).inputs(inputs)
                .extra(Map.of("conversation_id", "production-team")).build();

        try (var ignored = TeamModelPromptContextRegistry.open(new TeamModelPromptContext(
                "production-team", "session-1", "team-a", "leader", "leader",
                TeamPermissionScope.unrestricted(), Map.of("language", "en")))) {
            new TeamModelPromptRail().beforeModelCall(callback);
        }

        assertThat(promptBuilder.build()).contains("JiuwenSwarm Team Tool Contract", "Use `spawn_teammate`");
    }

    @Test
    void injectsWorkflowMonitorWorkspaceAndPermissionSectionsIntoCurrentRequest() {
        ModelCallInputs inputs = ModelCallInputs.builder().messages(new ArrayList<>(List.of(
                new SystemMessage("base", "base")))).build();
        AgentCallbackContext callback = AgentCallbackContext.builder().inputs(inputs)
                .extra(Map.of("conversation_id", "team-conversation")).build();
        Map<String, Object> metadata = Map.ofEntries(
                Map.entry("language", "en"), Map.entry("team_mode", "predefined"),
                Map.entry("task_id", "task-1"), Map.entry("task_title", "Investigate"),
                Map.entry("skill_revision", "revision-3"), Map.entry("team_workspace", "/tmp/team"),
                Map.entry("project_dir", "/tmp/project"), Map.entry("global_skills_dir", "/tmp/skills"),
                Map.entry("team_members", List.of(
                        Map.of("member_id", "leader", "display_name", "Lead", "role", "leader"),
                        Map.of("member_id", "worker", "display_name", "Worker", "role", "teammate"))),
                Map.entry("team_tasks", List.of(Map.of("task_id", "task-1", "title", "Investigate",
                        "status", "in_progress", "assignee", "leader"))));
        TeamPermissionScope permissions = new TeamPermissionScope(Set.of("create_task"), Set.of("/tmp/project"),
                Set.of(), Set.of(), Set.of("research"), Set.of("model-a"), Set.of("MODEL_KEY"));

        try (var ignored = TeamModelPromptContextRegistry.open(new TeamModelPromptContext(
                "team-conversation", "session-1", "team-a", "leader", "leader", permissions, metadata))) {
            new TeamModelPromptRail().beforeModelCall(callback);
        }

        assertThat(systemContent(inputs)).contains("Workflow (Predefined Team Mode)")
                .contains("Current Team Monitor Snapshot", "task-1", "revision-3")
                .contains("Delegated Team Permissions", "create_task", "MODEL_KEY")
                .contains("Project and Team Workspace File Policy", "Team Skill Storage Policy");
    }

    @Test
    void leavesOrdinaryAgentRequestWithoutTeamSections() {
        ModelCallInputs inputs = ModelCallInputs.builder().messages(new ArrayList<>(List.of(
                new SystemMessage("base", "base")))).build();
        inputs.setTools((java.util.List<Object>) (List<?>) toolInfos("read_file", "build_team", "spawn_teammate", "view_task"));
        AgentCallbackContext callback = AgentCallbackContext.builder().inputs(inputs)
                .extra(Map.of("conversation_id", "ordinary-conversation")).build();

        new TeamModelPromptRail().beforeModelCall(callback);

        assertThat(systemContent(inputs)).isEqualTo("base");
        assertThat(toolNames(inputs)).containsExactly("read_file");
    }

    @Test
    void filtersTeamToolsByRoleAndRosterModeForEachRequest() {
        ModelCallInputs leaderInputs = ModelCallInputs.builder().messages(new ArrayList<>()).build();
        leaderInputs.setTools((java.util.List<Object>) (List<?>) toolInfos("read_file", "build_team", "spawn_teammate", "create_task", "view_task",
                        "send_message"));
        AgentCallbackContext leaderCallback = AgentCallbackContext.builder().inputs(leaderInputs)
                .extra(Map.of("conversation_id", "locked-leader")).build();
        try (var ignored = TeamModelPromptContextRegistry.open(new TeamModelPromptContext(
                "locked-leader", "session-1", "team-a", "leader", "leader",
                TeamPermissionScope.unrestricted(), Map.of("language", "en", "team_mode", "predefined")))) {
            new TeamModelPromptRail().beforeModelCall(leaderCallback);
        }
        assertThat(toolNames(leaderInputs)).containsExactly(
                "read_file", "build_team", "create_task", "view_task", "send_message");

        ModelCallInputs memberInputs = ModelCallInputs.builder().messages(new ArrayList<>()).build();
        memberInputs.setTools((java.util.List<Object>) (List<?>) toolInfos("read_file", "build_team", "spawn_teammate", "create_task", "view_task",
                        "send_message"));
        AgentCallbackContext memberCallback = AgentCallbackContext.builder().inputs(memberInputs)
                .extra(Map.of("conversation_id", "team-member")).build();
        try (var ignored = TeamModelPromptContextRegistry.open(new TeamModelPromptContext(
                "team-member", "session-1", "team-a", "worker", "teammate",
                TeamPermissionScope.unrestricted(), Map.of("language", "en")))) {
            new TeamModelPromptRail().beforeModelCall(memberCallback);
        }
        assertThat(toolNames(memberInputs)).containsExactly("read_file", "view_task", "send_message");

        ModelCallInputs narrowedInputs = ModelCallInputs.builder().messages(new ArrayList<>()).build();
        narrowedInputs.setTools((java.util.List<Object>) (List<?>) toolInfos("build_team", "spawn_teammate", "create_task", "view_task"));
        AgentCallbackContext narrowedCallback = AgentCallbackContext.builder().inputs(narrowedInputs)
                .extra(Map.of("conversation_id", "narrowed-leader")).build();
        TeamPermissionScope createOnly = new TeamPermissionScope(Set.of("create_task"), Set.of(), Set.of(),
                Set.of(), Set.of(), Set.of(), Set.of());
        try (var ignored = TeamModelPromptContextRegistry.open(new TeamModelPromptContext(
                "narrowed-leader", "session-1", "team-a", "leader", "leader", createOnly,
                Map.of("language", "en")))) {
            new TeamModelPromptRail().beforeModelCall(narrowedCallback);
        }
        assertThat(toolNames(narrowedInputs)).containsExactly("create_task");
    }

    @Test
    void finalReviewCanInspectButCannotMutateTheTeam() {
        ModelCallInputs inputs = ModelCallInputs.builder().messages(new ArrayList<>()).build();
        inputs.setTools((java.util.List<Object>) (List<?>) toolInfos("build_team", "spawn_teammate", "create_task", "update_task",
                        "view_task", "list_members", "send_message"));
        AgentCallbackContext callback = AgentCallbackContext.builder().inputs(inputs)
                .extra(Map.of("conversation_id", "team-review")).build();

        try (var ignored = TeamModelPromptContextRegistry.open(new TeamModelPromptContext(
                "team-review", "session-1", "team-a", "leader", "leader",
                TeamPermissionScope.unrestricted(), Map.of("language", "en", "team_review", true)))) {
            new TeamModelPromptRail().beforeModelCall(callback);
        }

        assertThat(toolNames(inputs)).containsExactly("view_task", "list_members");
    }

    @Test
    void missingTeamModeUsesTheDynamicDefaultWorkflow() {
        TeamModelPromptContext context = new TeamModelPromptContext(
                "team-default", "session-default", "team-a", "leader", "leader",
                TeamPermissionScope.denyAll(), Map.of("language", "en"));

        assertThat(new TeamModelPromptRail().buildPrompt(context))
                .contains("Use `spawn_teammate`", "Scale dynamically as needed")
                .contains("JiuwenSwarm Team Tool Contract", "only executable Team operations")
                .contains("starts exactly once when assigned runnable work")
                .contains("leader performs the final review")
                .doesNotContain("spawn_member", "predefined Team");
    }

    @Test
    void memberProviderBuildsConcretePermissionPolicyRailWhenEnabled() {
        TeamPermissionPolicyRail rail = MemberRails.buildTeamPermissionPolicyRail(
                Map.of("permissions_config", Map.of(
                        "enabled", true,
                        "tools", List.of("create_task"),
                        "api_key", "must-not-leak")),
                null);

        assertThat(rail).isNotNull();
        assertThat(rail.buildContent()).contains("create_task").doesNotContain("must-not-leak", "api_key");
        assertThat(MemberRails.buildTeamPermissionPolicyRail(
                Map.of("permissions_config", Map.of("enabled", false)), null)).isNull();
    }

    @Test
    void acceptsOptionalNullMetadataWithoutLeakingItAcrossRequests() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("project_dir", null);
        TeamModelPromptContext context = new TeamModelPromptContext(
                "team-null-context", "session-null-context", "team-a", "worker", "teammate",
                TeamPermissionScope.denyAll(), metadata);

        assertThat(context.metadata()).containsEntry("project_dir", null);
    }

    private static String systemContent(ModelCallInputs inputs) {
        return inputs.getMessages().stream().filter(SystemMessage.class::isInstance).map(SystemMessage.class::cast)
                .map(SystemMessage::getContent).map(String::valueOf)
                .reduce((left, right) -> left + "\n" + right).orElse("");
    }

    private static List<ToolInfo> toolInfos(String... names) {
        List<ToolInfo> result = new ArrayList<>();
        for (String name : names) {
            result.add(ToolInfo.builder().name(name).build());
        }
        return List.copyOf(result);
    }

    private static List<String> toolNames(ModelCallInputs inputs) {
        return inputs.getTools().stream()
                .map(tool -> ((ToolInfo) tool).getName()).toList();
    }
}

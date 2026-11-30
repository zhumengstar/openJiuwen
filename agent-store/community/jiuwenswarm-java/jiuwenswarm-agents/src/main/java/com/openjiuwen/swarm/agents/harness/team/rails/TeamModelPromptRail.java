/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team.rails;

import com.openjiuwen.agentteams.agent.TeamRail;
import com.openjiuwen.agentteams.schema.team.TeamRole;
import com.openjiuwen.agentteams.tools.TeamMember;
import com.openjiuwen.agentteams.tools.database.TeamRecord;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.swarm.agents.harness.team.TeamModelPromptContext;
import com.openjiuwen.swarm.agents.harness.team.TeamModelPromptContextRegistry;
import com.openjiuwen.swarm.agents.harness.team.TeamModeResolver;
import com.openjiuwen.swarm.agents.harness.team.TeamPromptMessageSupport;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamPermissionScope;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Injects Python-compatible Team identity, workflow and live monitor state into one model request. */
public final class TeamModelPromptRail extends DeepAgentRail {
    public static final String MESSAGE_NAME = "jiuwenswarm.team";
    private static final Set<String> TEAM_TOOLS = Set.of("build_team", "spawn_teammate", "create_task",
            "update_task", "view_task", "list_members", "send_message");
    private static final Set<String> LEADER_TOOLS = TEAM_TOOLS;
    private static final Set<String> MEMBER_TOOLS = Set.of("view_task", "send_message");
    private static final Set<String> REVIEW_TOOLS = Set.of("view_task", "list_members");
    private volatile SystemPromptBuilder systemPromptBuilder;

    @Override
    public int priority() {
        return 12;
    }

    @Override
    public void init(Object agent) {
        if (agent instanceof ReActAgent reactAgent) {
            systemPromptBuilder = reactAgent.getSystemPromptBuilder();
        }
    }

    @Override
    public void uninit(Object agent) {
        SystemPromptBuilder builder = systemPromptBuilder;
        if (builder != null) {
            builder.removeSection(MESSAGE_NAME);
        }
        systemPromptBuilder = null;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext context) {
        String conversationId = conversationId(context);
        TeamModelPromptContext team = TeamModelPromptContextRegistry.get(conversationId).orElse(null);
        filterTeamTools(context, team);
        String content = team == null ? null : buildPrompt(team);
        SystemPromptBuilder builder = resolvePromptBuilder(context);
        if (builder == null) {
            // Keep the rail directly testable when no owning ReActAgent is present.
            TeamPromptMessageSupport.replaceSystemSection(context, MESSAGE_NAME, content);
            return;
        }
        builder.removeSection(MESSAGE_NAME);
        if (content != null && !content.isBlank()) {
            builder.addSection(new PromptSection(MESSAGE_NAME, Map.of("cn", content, "en", content), priority()));
        }
    }

    private SystemPromptBuilder resolvePromptBuilder(AgentCallbackContext context) {
        if (context != null && context.getAgent() instanceof ReActAgent reactAgent) {
            return reactAgent.getSystemPromptBuilder();
        }
        return systemPromptBuilder;
    }

    private static void filterTeamTools(AgentCallbackContext context, TeamModelPromptContext team) {
        if (context == null || !(context.getInputs() instanceof ModelCallInputs inputs)
                || inputs.getTools() == null || inputs.getTools().isEmpty()) {
            return;
        }
        Set<String> allowed = allowedTeamTools(team);
        // ModelCallInputs.getTools() is weakly typed (List<Object>); narrow each
        // entry to ToolInfo and keep non-tool entries untouched.
        List<Object> filtered = new ArrayList<>();
        for (Object toolObj : inputs.getTools()) {
            if (toolObj instanceof com.openjiuwen.core.foundation.tool.schema.ToolInfo tool
                    && (tool.getName() == null || !TEAM_TOOLS.contains(tool.getName())
                        || allowed.contains(tool.getName()))) {
                filtered.add(toolObj);
            } else if (!(toolObj instanceof com.openjiuwen.core.foundation.tool.schema.ToolInfo)) {
                filtered.add(toolObj);
            }
        }
        inputs.setTools(filtered);
    }

    private static Set<String> allowedTeamTools(TeamModelPromptContext team) {
        if (team == null) {
            return Set.of();
        }
        String role = text(team.memberRole(), "teammate");
        Set<String> roleAllowed;
        if (Set.of("leader", "team_leader").contains(role)) {
            if (Boolean.parseBoolean(text(team.metadata().get("team_review"), "false"))) {
                roleAllowed = REVIEW_TOOLS;
            } else {
                roleAllowed = "predefined".equals(TeamModeResolver.resolve(team.metadata()))
                    ? LEADER_TOOLS.stream().filter(tool -> !"spawn_teammate".equals(tool))
                            .collect(java.util.stream.Collectors.toUnmodifiableSet())
                    : LEADER_TOOLS;
            }
        } else {
            roleAllowed = Set.of("teammate", "member").contains(role) ? MEMBER_TOOLS : Set.of();
        }
        Set<String> delegated = team.permissions().tools();
        return delegated.contains("*") ? roleAllowed : roleAllowed.stream().filter(delegated::contains)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /** Build the complete Team prompt slice from one immutable request snapshot. */
    public String buildPrompt(TeamModelPromptContext context) {
        Map<String, Object> metadata = context.metadata();
        String language = text(metadata.get("language"), "cn");
        TeamRole role = role(context.memberRole());
        List<PromptSection> sections = new ArrayList<>();
        add(sections, TeamRail.buildTeamRoleSection(role, context.memberId(),
                text(metadata.get("teammate_mode"), "build_mode"), language));
        add(sections, TeamRail.buildTeamHittSection(role, humanMembers(metadata), language, context.memberId()));
        add(sections, TeamRail.buildTeamWorkflowSection(role, effectiveTeamMode(metadata), language));
        add(sections, TeamRail.buildTeamLifecycleSection(role, text(metadata.get("lifecycle"), "temporary"), language));
        add(sections, TeamRail.buildTeamPersonaSection(text(metadata.get("member_prompt"), ""), language));
        add(sections, TeamRail.buildTeamExtraSection(text(metadata.get("team_base_prompt"), ""), language));
        add(sections, TeamRail.buildTeamInfoSection(teamRecord(context, metadata),
                text(metadata.get("team_workspace_mount"), ".team/"),
                text(metadata.get("team_workspace"), ""), language));
        add(sections, TeamRail.buildTeamMembersSection(members(metadata), context.memberId(), language));
        sections.add(new PromptSection("team_monitor", Map.of(language, monitorSection(context)), 67));
        sections.add(new PromptSection("team_permissions", Map.of(language, permissionSection(context.permissions())), 68));
        sections.add(new PromptSection("team_workspace_report_paths",
                Map.of(language, workspaceSection(context.teamId(), metadata)), 69));
        sections.add(new PromptSection("team_skill_storage_policy",
                Map.of(language, skillSection(metadata)), 70));
        sections.add(new PromptSection("team_runtime_tool_contract",
                Map.of(language, runtimeToolContract(language)), 71));
        sections.sort(Comparator.comparingInt(PromptSection::getPriority));
        return sections.stream().map(section -> adaptSwarmToolNames(section.render(language)))
                .filter(value -> value != null && !value.isBlank()).reduce((left, right) -> left + "\n\n" + right)
                .orElse("");
    }

    private static String adaptSwarmToolNames(String prompt) {
        return prompt == null ? null : prompt.replace("spawn_member", "spawn_teammate");
    }

    private static String runtimeToolContract(String language) {
        if ("en".equals(language)) {
            return "# JiuwenSwarm Team Tool Contract\n\n"
                    + "The tools available in this request are the only executable Team operations. "
                    + "Use `build_team`, `spawn_teammate`, `create_task`, `update_task`, `view_task`, "
                    + "`list_members`, and `send_message` when their schemas are present. Do not call Team tools that "
                    + "are absent from the request, including `shutdown_member`, "
                    + "`clean_team`, `claim_task`, `submit_plan`, `approve_plan`, or `approve_tool`. "
                    + "A spawned teammate starts exactly once when assigned runnable work or when its mailbox "
                    + "first receives a message. `create_task` immediately enqueues runnable tasks; blocked tasks "
                    + "unlock only after every dependency completes. A teammate must use `send_message` to report "
                    + "results to the leader, and the leader performs the final review and user-facing summary.";
        }
        return "# JiuwenSwarm Team 工具契约\n\n"
                + "本次请求中实际提供的工具是唯一可执行的 Team 操作。Schema 存在时可使用 "
                + "`build_team`、`spawn_teammate`、`create_task`、`update_task`、`view_task` 和 "
                + "`list_members`、`send_message`。不得调用请求中不存在的 Team 工具，包括 "
                + "`shutdown_member`、`clean_team`、`claim_task`、`submit_plan`、`approve_plan` "
                + "和 `approve_tool`。新建成员在获得可执行任务或首次收到邮箱消息时只启动一次；"
                + "`create_task` 会立即将可运行任务入队，依赖任务全部完成后才解锁阻塞任务。"
                + "成员必须通过 `send_message` 向 Leader 回报结果，由 Leader 完成最终验收并汇总回复。";
    }

    private static String monitorSection(TeamModelPromptContext context) {
        Map<String, Object> metadata = context.metadata();
        StringBuilder prompt = new StringBuilder("# Current Team Monitor Snapshot\n\n");
        prompt.append("- Team ID: `").append(context.teamId()).append("`\n");
        prompt.append("- Current member: `").append(context.memberId()).append("`\n");
        prompt.append("- Current role: `").append(context.memberRole()).append("`\n");
        append(prompt, "- Current task ID: `", metadata.get("task_id"), "`\n");
        append(prompt, "- Current task title: ", metadata.get("task_title"), "\n");
        append(prompt, "- Shared Skill revision: `", metadata.get("skill_revision"), "`\n");
        List<Map<String, Object>> tasks = maps(metadata.get("team_tasks"));
        if (!tasks.isEmpty()) {
            prompt.append("\n## Task Board\n\n");
            for (Map<String, Object> task : tasks) {
                prompt.append("- `").append(text(task.get("task_id"), "unknown")).append("` ")
                        .append(text(task.get("status"), "unknown")).append("; assignee=")
                        .append(text(task.get("assignee"), "unassigned")).append("; title=")
                        .append(text(task.get("title"), "untitled")).append("\n");
            }
        }
        prompt.append("\nTreat this snapshot as read-only context. Use Team tools for every state change; ")
                .append("do not claim a task changed until its tool result confirms the write.");
        return prompt.toString();
    }

    private static String permissionSection(TeamPermissionScope permissions) {
        return "# Delegated Team Permissions\n\n"
                + "The member may use only the following delegated scope. An empty category denies that category.\n\n"
                + "- Tools: " + values(permissions.tools()) + "\n"
                + "- Read roots: " + values(permissions.readRoots()) + "\n"
                + "- Write roots: " + values(permissions.writeRoots()) + "\n"
                + "- Network hosts: " + values(permissions.networkHosts()) + "\n"
                + "- Skills: " + values(permissions.skills()) + "\n"
                + "- Models: " + values(permissions.models()) + "\n"
                + "- Delegated credential names: " + values(permissions.credentials()) + "\n"
                + "Never infer or request credential values from these names.";
    }

    private static String workspaceSection(String teamId, Map<String, Object> metadata) {
        return new TeamWorkspaceReportPathRail(text(metadata.get("team_workspace"), ".team"),
                blankToNull(text(metadata.get("project_dir"), "")), teamId,
                text(metadata.get("language"), "cn")).buildContent();
    }

    private static String skillSection(Map<String, Object> metadata) {
        TeamSkillStoragePolicyRail rail = new TeamSkillStoragePolicyRail(
                text(metadata.get("global_skills_dir"), "skills"),
                blankToNull(text(metadata.get("team_workspace"), "")),
                blankToNull(text(metadata.get("team_skill_visibility_file"), "")));
        return "en".equals(text(metadata.get("language"), "cn")) ? rail.buildEnContent() : rail.buildCnContent();
    }

    private static TeamRecord teamRecord(TeamModelPromptContext context, Map<String, Object> metadata) {
        return TeamRecord.builder().teamName(context.teamId())
                .displayName(text(metadata.get("team_display_name"), context.teamId()))
                .desc(text(metadata.get("team_description"), ""))
                .leaderMemberName(text(metadata.get("leader_member_id"), ""))
                .build();
    }

    private static List<TeamMember> members(Map<String, Object> metadata) {
        List<TeamMember> result = new ArrayList<>();
        for (Map<String, Object> value : maps(metadata.get("team_members"))) {
            String memberId = text(value.get("member_id"), text(value.get("member_name"), ""));
            if (!memberId.isBlank()) {
                result.add(TeamMember.builder().memberName(memberId)
                        .displayName(text(value.get("display_name"), memberId))
                        .description(text(value.get("description"), text(value.get("desc"), "")))
                        .role(role(text(value.get("role"), "teammate"))).build());
            }
        }
        return result;
    }

    private static List<String> humanMembers(Map<String, Object> metadata) {
        return maps(metadata.get("team_members")).stream()
                .filter(member -> "human_agent".equals(text(member.get("role"), "")))
                .map(member -> text(member.get("member_id"), text(member.get("member_name"), "")))
                .filter(value -> !value.isBlank()).sorted().toList();
    }

    private static String effectiveTeamMode(Map<String, Object> metadata) {
        Object resolved = metadata.get("team_mode");
        return resolved == null || String.valueOf(resolved).isBlank()
                ? TeamModeResolver.resolve(metadata) : String.valueOf(resolved).strip();
    }

    private static List<Map<String, Object>> maps(Object value) {
        if (!(value instanceof Iterable<?> values)) {
            return List.of();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : values) {
            if (item instanceof Map<?, ?> map) {
                Map<String, Object> copy = new LinkedHashMap<>();
                map.forEach((key, nested) -> copy.put(String.valueOf(key), nested));
                result.add(copy);
            }
        }
        return result;
    }

    private static TeamRole role(String value) {
        return switch (text(value, "teammate")) {
            case "leader" -> TeamRole.LEADER;
            case "human_agent", "human" -> TeamRole.HUMAN_AGENT;
            case "user" -> TeamRole.USER;
            default -> TeamRole.MEMBER;
        };
    }

    private static void add(List<PromptSection> sections, PromptSection section) {
        if (section != null) {
            sections.add(section);
        }
    }

    private static void append(StringBuilder target, String prefix, Object value, String suffix) {
        if (value != null && !String.valueOf(value).isBlank()) {
            target.append(prefix).append(String.valueOf(value).replace('\n', ' ').replace('\r', ' ')).append(suffix);
        }
    }

    private static String values(Iterable<String> values) {
        List<String> clean = new ArrayList<>();
        values.forEach(value -> clean.add("`" + value.replace("`", "") + "`"));
        return clean.isEmpty() ? "none" : String.join(", ", clean);
    }

    private static String text(Object value, String fallback) {
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value).strip();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String conversationId(AgentCallbackContext context) {
        if (context != null && context.getSession() != null
                && context.getSession().getSessionId() != null) {
            return context.getSession().getSessionId();
        }
        Map<String, Object> extra = context == null ? Map.of() : context.getExtra();
        for (String key : List.of("conversation_id", "session_id")) {
            Object value = extra == null ? null : extra.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return String.valueOf(value).strip();
            }
        }
        return "";
    }
}

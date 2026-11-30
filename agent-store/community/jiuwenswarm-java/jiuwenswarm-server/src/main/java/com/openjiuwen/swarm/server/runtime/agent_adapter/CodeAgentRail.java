/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import com.openjiuwen.core.foundation.tool.ToolCard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Pure-function helpers for the {@code CodeAgentRail} (custom sub-agent
 * tool registration).
 *
 * <p>Mirrors the first half of Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/code_agent_rail.py}
 * (constants + filter logic + tool-card builder). The {@code AgentTool}
 * class itself depends on
 * {@code openjiuwen.harness.tools.base_tool.ToolOutput} and
 * {@code openjiuwen.harness.factory.create_deep_agent} which are not
 * yet in the agent-core-java 0.1.14 SDK; that class is left as a
 * {@code blocked-by-implementation} stub for a follow-up commit.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Constants: migrated.</li>
 *   <li>{@code _filter_tool_cards}, {@code _build_display_to_internal_mapping},
 *       {@code _build_agent_tool_card}: migrated.</li>
 *   <li>{@code AgentTool}, {@code CodeAgentRail} classes:
 *       {@code blocked-by-implementation}.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class CodeAgentRail {

    /** Subdirectory under the parent workspace where sub-agent workspaces live. */
    public static final String SUB_AGENTS_DIR = "sub_agents";

    /**
     * Tool names that must never be delegated to a sub-agent. Mirrors
     * Python's {@code DISALLOWED_FOR_SUBAGENTS} frozenset.
     */
    public static final Set<String> DISALLOWED_FOR_SUBAGENTS = Set.of(
            "Agent", "task", "enter_plan_mode", "exit_plan_mode",
            "ask_user_question", "task_stop", "switch_mode");

    /**
     * User-facing tool groups for the agent-definition UI. Mirrors Python's
     * {@code TOOL_GROUPS} dict.
     */
    public static final Map<String, List<String>> TOOL_GROUPS;
    static {
        Map<String, List<String>> m = new LinkedHashMap<>();
        m.put("核心", List.of("Read", "Write", "Edit", "Bash", "LS"));
        m.put("搜索", List.of("Grep", "Glob", "WebSearch", "WebFetch"));
        m.put("代码智能", List.of("LSP", "TodoWrite", "TodoList"));
        m.put("高级", List.of("MemorySearch", "MemoryGet", "WriteMemory", "EditMemory",
                "CronCreate", "CronList", "CronDelete", "SkillTool"));
        m.put("可视化", List.of("VisionQA", "ImageOCR", "AudioTranscribe"));
        TOOL_GROUPS = Collections.unmodifiableMap(m);
    }

    /**
     * Display name → internal SDK name mapping. Mirrors Python's
     * {@code _DISPLAY_TO_INTERNAL} dict (defined locally to avoid
     * triggering prompt_toolkit via cli.ui.__init__ → repl.py).
     */
    public static final Map<String, String> DISPLAY_TO_INTERNAL;
    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("Read", "read_file");
        m.put("Write", "write_file");
        m.put("Edit", "edit_file");
        m.put("Bash", "bash");
        m.put("Grep", "grep");
        m.put("Glob", "glob");
        m.put("LS", "ls");
        m.put("ListDir", "ls");
        m.put("TodoWrite", "todo_create");
        m.put("TodoList", "todo_list");
        m.put("WebSearch", "web_search");
        m.put("WebFetch", "web_fetch");
        m.put("ImageOCR", "image_ocr");
        m.put("VisionQA", "visual_question_answering");
        m.put("AudioTranscribe", "audio_transcription");
        m.put("AudioQA", "audio_question_answering");
        m.put("AudioMetadata", "audio_metadata");
        DISPLAY_TO_INTERNAL = Collections.unmodifiableMap(m);
    }

    private CodeAgentRail() {
    }

    /**
     * Build the reverse mapping (display name → internal name). Trivial
     * accessor kept for parity with the Python
     * {@code _build_display_to_internal_mapping} helper.
     */
    public static Map<String, String> buildDisplayToInternalMapping() {
        return DISPLAY_TO_INTERNAL;
    }

    /**
     * Filter {@code ToolCard} instances by an agent definition's
     * {@code tools} / {@code disallowed_tools} fields.
     *
     * <p>{@code allowedTools = ["*"]} means "all". Specific names are
     * matched against both the display name and the internal SDK name,
     * so either form passes.
     */
    public static List<ToolCard> filterToolCards(List<ToolCard> allToolCards,
                                                 List<String> allowedTools,
                                                 List<String> disallowedTools) {
        List<ToolCard> result;
        if (List.of("*").equals(allowedTools)) {
            result = new ArrayList<>(allToolCards);
        } else {
            Set<String> targetNames = new HashSet<>();
            for (String name : allowedTools) {
                targetNames.add(DISPLAY_TO_INTERNAL.getOrDefault(name, name));
                targetNames.add(name);
            }
            result = new ArrayList<>();
            for (ToolCard tc : allToolCards) {
                if (tc == null) {
                    continue;
                }
                if (targetNames.contains(tc.getName())) {
                    result.add(tc);
                }
            }
        }
        if (disallowedTools != null && !disallowedTools.isEmpty()) {
            Set<String> disallowedInternal = new HashSet<>();
            for (String name : disallowedTools) {
                disallowedInternal.add(DISPLAY_TO_INTERNAL.getOrDefault(name, name));
                disallowedInternal.add(name);
            }
            List<ToolCard> filtered = new ArrayList<>();
            for (ToolCard tc : result) {
                if (tc == null) {
                    continue;
                }
                if (!disallowedInternal.contains(tc.getName())) {
                    filtered.add(tc);
                }
            }
            result = filtered;
        }
        return result;
    }

    /**
     * Build the {@code Agent} tool card that lets the parent agent
     * dispatch tasks to a custom sub-agent. Mirrors Python's
     * {@code _build_agent_tool_card}.
     */
    public static ToolCard buildAgentToolCard(List<AgentDefinition> customAgents, String agentId) {
        List<String> lines = new ArrayList<>();
        lines.add("Launch a new agent to handle complex, multi-step tasks autonomously.");
        lines.add("");
        lines.add("Available custom agents (created via /agents):");
        if (customAgents != null) {
            for (AgentDefinition def : customAgents) {
                if (def == null) {
                    continue;
                }
                String desc = def.getWhenToUse() != null ? def.getWhenToUse() : def.getDescription();
                String toolsDesc = (def.getTools() != null && !def.getTools().isEmpty())
                        ? String.join(", ", def.getTools()) : "*";
                lines.add("- " + def.getName() + ": " + desc + " (Tools: " + toolsDesc + ")");
            }
        }
        lines.add("");
        lines.add("Usage notes:");
        lines.add("- Each agent starts fresh — provide complete context in the prompt");
        lines.add("- Clearly tell the agent whether you expect it to write code or just to do research");
        lines.add("- Never delegate understanding — write prompts that prove you understood the task");
        lines.add("- Delegate the COMPLETE task, not just the analysis portion");
        lines.add("- Use background=True for independent parallel work");
        lines.add("- You can also invoke agents via @agent-<name> syntax in user messages");

        String toolId = (agentId != null && !agentId.isEmpty())
                ? "agent_tool_" + agentId
                : "agent_tool_" + UUID.randomUUID().toString().replace("-", "");

        Map<String, Object> inputParams = new LinkedHashMap<>();
        Map<String, Object> properties = new LinkedHashMap<>();
        Map<String, Object> description = new LinkedHashMap<>();
        description.put("type", "string");
        description.put("description", "A short (3-5 word) description of the task");
        properties.put("description", description);

        Map<String, Object> prompt = new LinkedHashMap<>();
        prompt.put("type", "string");
        prompt.put("description", "The task for the agent to perform");
        properties.put("prompt", prompt);

        Map<String, Object> subagentType = new LinkedHashMap<>();
        subagentType.put("type", "string");
        subagentType.put("description", "The name of the custom agent to use");
        properties.put("subagent_type", subagentType);

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("type", "string");
        model.put("enum", List.of("sonnet", "opus", "haiku"));
        model.put("description", "Optional model override");
        properties.put("model", model);

        Map<String, Object> background = new LinkedHashMap<>();
        background.put("type", "boolean");
        background.put("description", "Run in background. You will be notified when complete.");
        background.put("default", false);
        properties.put("background", background);

        inputParams.put("type", "object");
        inputParams.put("properties", properties);
        inputParams.put("required", List.of("description", "prompt", "subagent_type"));

        return ToolCard.builder()
                .id(toolId)
                .name("Agent")
                .description(String.join("\n", lines))
                .inputParams(inputParams)
                .build();
    }

    /**
     * Minimal {@code AgentDefinition} view. Mirrors the Python
     * {@code AgentDefinition} fields that the helper reads.
     *
     * <p>The full agent-definition class lives in
     * {@code jiuwenswarm.agents.harness.team.config_loader} and is not
     * yet translated; this record is the minimum needed by
     * {@link #buildAgentToolCard}.
     */
    public record AgentDefinition(String name, String description, String whenToUse,
                                   List<String> tools) {
        public AgentDefinition {
            if (tools == null) {
                tools = List.of();
            }
        }
        public String getName() { return name; }
        public String getDescription() { return description; }
        public String getWhenToUse() { return whenToUse; }
        public List<String> getTools() { return tools; }
    }
}

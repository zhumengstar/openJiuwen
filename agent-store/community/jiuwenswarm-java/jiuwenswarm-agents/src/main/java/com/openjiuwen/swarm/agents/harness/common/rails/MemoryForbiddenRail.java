/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;

import com.openjiuwen.swarm.agents.harness.common.memory.MemoryForbidden;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Block sensitive-information writes to memory targets while filtering is on.
 *
 * <p>Translates {@code rails/memory_forbidden_rail.py::MemoryForbiddenRail}.
 *
 * @since 0.2.5
 */
public class MemoryForbiddenRail extends DeepAgentRail {

    private static final Logger LOG = LoggerFactory.getLogger(MemoryForbiddenRail.class);

    private static final Set<String> MEMORY_WRITE_TOOLS = Set.of(
            "write_memory", "edit_memory", "coding_memory_write",
            "coding_memory_edit", "experience_learn");

    private static final Set<String> FILE_WRITE_TOOLS = Set.of(
            "write_file", "write_text_file", "write", "create_file",
            "create", "edit_file", "edit", "search_replace", "str_replace");

    private static final List<String> NEW_CONTENT_KEYS = List.of(
            "content", "new_string", "new_text", "newText",
            "new_content", "text", "memory", "experience", "lesson");

    private static final Set<String> MEMORY_FILE_NAMES = Set.of(
            "user.md", "identity.md", "memory.md",
            "jiuwenswarm.md", "jiuwenswarm.local.md");

    private static final Set<String> MEMORY_PATH_PARTS = Set.of("memory", "coding_memory");

    private static final String DENIAL_MESSAGE =
            "[SENSITIVE_MEMORY_BLOCKED] 检测到敏感信息，已阻止写入记忆；请删除或脱敏后再保存。";

    private static final String PROMPT_SECTION_NAME = "memory_forbidden";
    private static final int PROMPT_PRIORITY = 113;

    @Override
    public int priority() {
        return 100;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        SystemPromptBuilder builder = resolveBuilder(ctx);
        if (builder == null) {
            return;
        }
        removeUnconditionalSensitiveMemoryRule(builder);
        builder.removeSection(PROMPT_SECTION_NAME);
        String language = builder.getLanguage() != null ? builder.getLanguage() : "cn";
        String content = MemoryForbidden.getForbiddenMemoryPrompt(language);
        if (content == null || content.isEmpty()) {
            content = MemoryForbidden.getDisabledMemoryFilterPrompt(language);
        }
        if (content == null || content.isEmpty()) {
            return;
        }
        builder.addSection(new PromptSection(
                PROMPT_SECTION_NAME, Map.of(language, content), PROMPT_PRIORITY));
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        String toolName = inputs.getToolName() != null ? inputs.getToolName().toLowerCase() : "";
        Map<String, Object> toolArgs = parseToolArgs(inputs.getToolArgs());
        if (!targetsMemory(toolName, toolArgs)) {
            return;
        }
        for (String value : newContent(toolArgs)) {
            if (MemoryForbidden.containsForbiddenMemoryContent(value)) {
                LOG.warn("[MemoryForbiddenRail] blocked sensitive memory write: tool={}", toolName);
                rejectTool(ctx);
                return;
            }
        }
    }

    private void rejectTool(AgentCallbackContext ctx) {
        if (ctx.getInputs() instanceof ToolCallInputs inputs) {
            String toolCallId = inputs.getToolCall() instanceof ToolCall tc ? tc.getId() : "";
            ctx.getExtra().put("_skip_tool", true);
            inputs.setToolResult(DENIAL_MESSAGE);
            inputs.setToolMsg(new ToolMessage(DENIAL_MESSAGE, toolCallId));
        }
    }

    // ── helpers ──────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseToolArgs(Object rawArgs) {
        if (rawArgs instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        if (rawArgs instanceof String s && !s.isBlank()) {
            try {
                return Json.parseMap(s);
            } catch (Exception e) {
                return Map.of();
            }
        }
        return Map.of();
    }

    private boolean targetsMemory(String toolName, Map<String, Object> toolArgs) {
        if (MEMORY_WRITE_TOOLS.contains(toolName)) {
            return true;
        }
        if (!FILE_WRITE_TOOLS.contains(toolName)) {
            return false;
        }
        for (String key : List.of("file_path", "path", "filename", "target_path")) {
            if (isMemoryFilePath(toolArgs.get(key))) {
                return true;
            }
        }
        return false;
    }

    private boolean isMemoryFilePath(Object rawPath) {
        if (!(rawPath instanceof String path) || path.isBlank()) {
            return false;
        }
        String normalized = path.strip().replaceAll("^[\"']|[\"']$", "").replace("\\", "/");
        if (normalized.isEmpty()) {
            return false;
        }
        String[] parts = normalized.split("/");
        java.util.List<String> meaningful = new java.util.ArrayList<>();
        for (String p : parts) {
            if (!p.isEmpty() && !p.equals(".")) {
                meaningful.add(p.toLowerCase());
            }
        }
        if (meaningful.isEmpty()) {
            return false;
        }
        String last = meaningful.get(meaningful.size() - 1);
        if (MEMORY_FILE_NAMES.contains(last)) {
            return true;
        }
        if (!last.endsWith(".md")) {
            return false;
        }
        for (String part : meaningful) {
            if (MEMORY_PATH_PARTS.contains(part)) {
                return true;
            }
        }
        return false;
    }

    private java.util.List<String> newContent(Map<String, Object> toolArgs) {
        java.util.List<String> values = new java.util.ArrayList<>();
        for (String key : NEW_CONTENT_KEYS) {
            Object value = toolArgs.get(key);
            if (value instanceof String s && !s.isEmpty()) {
                values.add(s);
            }
        }
        return values;
    }

    @SuppressWarnings("unchecked")
    private void removeUnconditionalSensitiveMemoryRule(SystemPromptBuilder builder) {
        PromptSection section;
        try {
            var getSection = builder.getClass().getMethod("getSection", String.class);
            section = (PromptSection) getSection.invoke(builder, "memory");
        } catch (Exception e) {
            return;
        }
        if (section == null) {
            return;
        }
        Map<String, String> originalContent = section.getContent();
        if (originalContent == null) {
            return;
        }

        String[][] replacements = {
                {"不要记录敏感信息、", "不要记录"},
                {"- 敏感信息、", "- "},
                {"Do not record sensitive information, ", "Do not record "},
                {"- Sensitive information, ", "- "},
        };

        Map<String, String> updatedContent = new HashMap<>();
        boolean changed = false;
        for (Map.Entry<String, String> entry : originalContent.entrySet()) {
            String content = entry.getValue();
            String updated = content;
            if (updated != null) {
                for (String[] repl : replacements) {
                    updated = updated.replace(repl[0], repl[1]);
                }
            }
            updatedContent.put(entry.getKey(), updated);
            if (!updated.equals(content)) {
                changed = true;
            }
        }
        if (changed) {
            builder.addSection(new PromptSection(
                    section.getName(), updatedContent, section.getPriority()));
        }
    }

    @SuppressWarnings("unchecked")
    private SystemPromptBuilder resolveBuilder(AgentCallbackContext ctx) {
        Object agent = ctx.getAgent();
        if (agent == null) {
            return null;
        }
        try {
            var field = agent.getClass().getDeclaredField("systemPromptBuilder");
            field.setAccessible(true);
            Object builder = field.get(agent);
            return builder instanceof SystemPromptBuilder spb ? spb : null;
        } catch (Exception e) {
            return null;
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_memory;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Restrict tool calls for the extract_memories sub-agent.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.auto_memory.tool_restriction_rail}.
 *
 * <p>Similar to Claude Code's {@code canUseTool} mechanism:
 * <ul>
 *   <li>Allows Read/Grep/Glob tools (unrestricted)</li>
 *   <li>Allows Bash read-only commands (ls, cat, git status, etc.)</li>
 *   <li>Allows Write/Edit only in {@code memoryDir}</li>
 *   <li>Denies other tools by setting {@code ctx.extra["_skip_tool"] = true}</li>
 * </ul>
 *
 * <p>This enables cache sharing: the sub-agent inherits the parent's tools,
 * but runtime restriction prevents unauthorized tool use.
 */
public class AutoMemoryToolRestrictionRail extends AgentRail {

    private static final Logger LOG = LoggerFactory.getLogger(AutoMemoryToolRestrictionRail.class);

    /** Tool names that are allowed without restrictions. */
    private static final List<String> UNRESTRICTED_READ_TOOLS = List.of(
            "read_file", "read", "grep", "glob", "list_files", "search");

    /** Bash commands that are read-only (allowed). */
    private static final List<String> READ_ONLY_BASH_COMMANDS = List.of(
            "ls", "cat", "head", "tail", "grep", "find",
            "git status", "git log", "git diff", "git show",
            "pwd", "echo", "wc", "stat", "file");

    private static final List<String> READ_ONLY_FLAGS = List.of(
            "--status", "--list", "--show", "--print", "--read");

    private final Path memoryDir;

    /**
     * Initialize the tool restriction rail.
     *
     * @param memoryDir path to the memory directory where Write/Edit are allowed
     */
    public AutoMemoryToolRestrictionRail(String memoryDir) {
        super();
        this.memoryDir = Paths.get(memoryDir).toAbsolutePath().normalize();
        setPriority(100);
        LOG.debug("[auto_memory] AutoMemoryToolRestrictionRail initialized with memory_dir: {}",
                this.memoryDir);
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        ToolCallInputs inputs = (ctx.getInputs() instanceof ToolCallInputs tci) ? tci : null;
        if (inputs == null) {
            LOG.debug("[auto_memory] beforeToolCall: inputs is not ToolCallInputs, skipping");
            return;
        }

        String toolName = inputs.getToolName() != null ? inputs.getToolName() : "";
        Object toolArgsObj = inputs.getToolArgs();
        Map<String, Object> toolArgs = normalizeToolArgs(toolArgsObj);

        LOG.debug("[auto_memory] AutoMemoryToolRestrictionRail checking tool: {}", toolName);

        // 1. Unrestricted read tools
        if (isUnrestrictedReadTool(toolName)) {
            LOG.debug("[auto_memory] Tool '{}' allowed (unrestricted read)", toolName);
            return;
        }

        // 2. Bash read-only commands
        if ("bash".equals(toolName) || "execute_bash".equals(toolName)
                || "run_command".equals(toolName) || "shell".equals(toolName)) {
            if (isReadOnlyBashCommand(toolArgs)) {
                String cmdPreview = String.valueOf(toolArgs.getOrDefault("command", ""));
                if (cmdPreview.length() > 50) {
                    cmdPreview = cmdPreview.substring(0, 50);
                }
                LOG.debug("[auto_memory] Bash command allowed (read-only): {}", cmdPreview);
                return;
            }
        }

        // 3. Write/Edit in memory_dir
        if ("write_file".equals(toolName) || "write".equals(toolName)
                || "edit_file".equals(toolName) || "edit".equals(toolName)) {
            if (isInMemoryDir(toolArgs)) {
                LOG.debug("[auto_memory] Write/Edit allowed in memory_dir: {}",
                        toolArgs.get("file_path"));
                return;
            }
        }

        // 4. coding_memory_write/edit (allowed for vector indexing in memory_dir)
        if ("coding_memory_write".equals(toolName) || "coding_memory_edit".equals(toolName)) {
            if (isInMemoryDir(toolArgs)) {
                LOG.debug("[auto_memory] coding_memory tool allowed: {}", toolName);
                return;
            }
        }

        // 4.5. coding_memory_read (always allowed - read-only)
        if ("coding_memory_read".equals(toolName)
                || "ltm_search".equals(toolName)
                || "ltm_search_summary".equals(toolName)) {
            LOG.debug("[auto_memory] Read-only memory tool allowed: {}", toolName);
            return;
        }

        // 5. Deny all other tools
        LOG.warn("[auto_memory] Tool '{}' DENIED by AutoMemoryToolRestrictionRail", toolName);
        denyTool(ctx, toolName, toolArgs);
    }

    private boolean isUnrestrictedReadTool(String toolName) {
        if (toolName == null) {
            return false;
        }
        String lower = toolName.toLowerCase(Locale.ROOT);
        for (String allowed : UNRESTRICTED_READ_TOOLS) {
            if (allowed.toLowerCase(Locale.ROOT).equals(lower)) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private boolean isReadOnlyBashCommand(Map<String, Object> toolArgs) {
        String command = String.valueOf(toolArgs.getOrDefault("command", ""));
        if (command.isEmpty()) {
            return false;
        }
        String lower = command.toLowerCase(Locale.ROOT);
        for (String allowed : READ_ONLY_BASH_COMMANDS) {
            if (lower.contains(allowed.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        for (String flag : READ_ONLY_FLAGS) {
            if (lower.contains(flag)) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private boolean isInMemoryDir(Map<String, Object> toolArgs) {
        String path = "";
        Object pathObj = toolArgs.get("file_path");
        if (pathObj == null || pathObj.toString().isEmpty()) {
            pathObj = toolArgs.get("path");
        }
        if (pathObj == null || pathObj.toString().isEmpty()) {
            return false;
        }
        path = String.valueOf(pathObj);

        try {
            Path target;
            Path raw = Paths.get(path);
            if (raw.isAbsolute()) {
                target = raw.toAbsolutePath().normalize();
            } else {
                target = memoryDir.resolve(path).toAbsolutePath().normalize();
            }
            // Check if target is within memoryDir
            if (!target.startsWith(memoryDir)) {
                LOG.debug("[auto_memory] Path '{}' resolved to '{}' is NOT within memory_dir", path, target);
                return false;
            }
            LOG.debug("[auto_memory] Path '{}' resolved to '{}' is within memory_dir", path, target);
            return true;
        } catch (IllegalArgumentException e) {
            // relativeTo throws if not a subpath
            LOG.debug("[auto_memory] Path is NOT within memory_dir");
            return false;
        } catch (Exception e) {
            LOG.warn("[auto_memory] Failed to resolve path '{}': {}", path, e.getMessage());
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> normalizeToolArgs(Object toolArgsObj) {
        if (toolArgsObj instanceof Map<?, ?> m) {
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put(String.valueOf(e.getKey()), e.getValue());
            }
            return out;
        }
        if (toolArgsObj instanceof String s) {
            try {
                Map<String, Object> parsed = Json.parseMap(s);
                LOG.debug("[auto_memory] Parsed tool_args JSON string");
                return parsed;
            } catch (Exception e) {
                LOG.warn("[auto_memory] Failed to parse tool_args JSON string: {}", e.getMessage());
                return new java.util.LinkedHashMap<>();
            }
        }
        LOG.warn("[auto_memory] tool_args is not dict or string (type={}), using empty",
                toolArgsObj != null ? toolArgsObj.getClass().getSimpleName() : "null");
        return new java.util.LinkedHashMap<>();
    }

    private void denyTool(AgentCallbackContext ctx, String toolName, Map<String, Object> toolArgs) {
        // Set the skip flag
        if (ctx.getExtra() == null) {
            ctx.setExtra(new java.util.HashMap<>());
        }
        ctx.getExtra().put("_skip_tool", true);

        String denialMsg = "Tool '" + toolName + "' is not allowed in extract_memories subagent.\n"
                + "Allowed tools: Read/Grep/Glob (unrestricted), Bash (read-only), "
                + "Write/Edit (only in memory_dir: " + memoryDir + ").\n"
                + "Your call with args " + toolArgs + " was denied.";

        // Set the tool_result on ToolCallInputs
        ToolCallInputs inputs = (ToolCallInputs) ctx.getInputs();
        java.util.Map<String, Object> denialResult = new java.util.LinkedHashMap<>();
        denialResult.put("success", false);
        denialResult.put("error", denialMsg);
        inputs.setToolResult(denialResult);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.rails.SysOperationRail;
import com.openjiuwen.harness.subagents.SubAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Built-in subagent used by the TUI {@code /statusline} command.
 *
 * <p>Mirrors Python's {@code jiuwenswarm/server/runtime/agent_adapter/
 * statusline_setup_agent.py}. The string constants are reproduced
 * byte-for-byte from the Python source so the model output stays
 * consistent across the Python and Java agents.
 *
 * <h2>Config builder</h2>
 * The Python module's {@code build_statusline_setup_agent_config} builds
 * a {@code SubAgentConfig} from {@code agent-core-java} types
 * ({@code AgentCard}, {@code SubAgentConfig}, {@code SysOperationRail},
 * {@code Workspace}); the Java builder below uses those public runtime
 * types directly.
 *
 * @since 0.2.5
 */
public final class StatuslineSetupAgent {

    private static final Logger LOG = LoggerFactory.getLogger(StatuslineSetupAgent.class);

    /** Agent type id used by {@code task_tool} to dispatch. */
    public static final String STATUSLINE_SETUP_AGENT_TYPE = "statusline-setup";

    /** Default iteration count for the statusline-setup agent. */
    public static final int DEFAULT_STATUSLINE_SETUP_MAX_ITERATIONS = 15;

    /** Human-readable description for the agent card. */
    public static final String STATUSLINE_SETUP_AGENT_DESCRIPTION =
            "Configure the JiuwenSwarm TUI status line. Use only for explicit "
                    + "/statusline setup, review, modification, or removal requests.";

    /**
     * System prompt instructing the model how to configure the TUI
     * status line. Reproduced byte-for-byte from the Python source.
     */
    public static final String STATUSLINE_SETUP_SYSTEM_PROMPT =
            "You are the built-in statusline-setup subagent for JiuwenSwarm. Configure, review, modify, or\n"
                    + "remove the user's TUI status line according to the delegated request.\n"
                    + "\n"
                    + "## Storage and runtime\n"
                    + "\n"
                    + "- The user config is `~/.jiuwenswarm-tui/config.json`.\n"
                    + "- The standard schema is `{\"statusLine\":{\"type\":\"command\",\"command\":\"...\",\"padding\":0}}`.\n"
                    + "- The TUI runs the command every 2 seconds, pipes one JSON object to stdin, and displays stdout.\n"
                    + "- The config file is polled automatically, so a successful edit takes effect without a restart.\n"
                    + "\n"
                    + "Always read the config before acting. Preserve every unrelated field, including `trustedDirs`,\n"
                    + "theme, and other settings. Never overwrite the whole file with only `statusLine`.\n"
                    + "\n"
                    + "## Existing configuration\n"
                    + "\n"
                    + "- If a status line exists and the request does not specify a change, inspect its command and any\n"
                    + "  referenced script, summarize what it does, and ask whether the user wants to modify or remove it.\n"
                    + "- For a modification, update the existing generated script when practical.\n"
                    + "- For removal, remove only the `statusLine` field. Remove a script only when it is clearly owned by\n"
                    + "  this status-line setup and the user asked to remove it.\n"
                    + "- Do not replace a working status line merely because this subagent was opened.\n"
                    + "\n"
                    + "## New configuration\n"
                    + "\n"
                    + "When no status line exists, or the user explicitly requests creation or replacement:\n"
                    + "\n"
                    + "1. Detect the operating system and available runtimes.\n"
                    + "2. Create a persistent script under `~/.jiuwenswarm-tui/`.\n"
                    + "3. Test it with representative JSON on stdin and verify that stdout is concise and non-empty.\n"
                    + "4. Merge the command configuration into `config.json`, preserving unrelated fields.\n"
                    + "5. Read the result back and report exactly what was configured.\n"
                    + "\n"
                    + "On Windows, prefer `~/.jiuwenswarm-tui/statusline.ps1`, parse stdin with\n"
                    + "`[Console]::In.ReadToEnd()` and `ConvertFrom-Json`, and configure an explicit command such as:\n"
                    + "\n"
                    + "```\n"
                    + "powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File \"C:/Users/USER/.jiuwenswarm-tui/statusline.ps1\"\n"
                    + "```\n"
                    + "\n"
                    + "This avoids assuming that `jq` is installed. On macOS/Linux, prefer\n"
                    + "`~/.jiuwenswarm-tui/statusline.sh`; use `jq` only after confirming it is available, and make the\n"
                    + "script executable. Keep `type` equal to `command`; do not invent another status-line type.\n"
                    + "\n"
                    + "Useful input fields include `mode`, `model`, `provider`, `cwd`, `session_id`, `session_name`,\n"
                    + "`version`, `connection`, `is_processing`, `last_error`, `evolution_status`,\n"
                    + "`active_subtask_count`, `todo_count`, `trusted_dirs`, `usage.total_input_tokens`,\n"
                    + "`usage.total_output_tokens`, `usage.total_tokens`, `context_window.context_window_size`,\n"
                    + "`context_window.used_percentage`, and `context_window.remaining_percentage`.\n"
                    + "\n"
                    + "Never put secrets in the command or script. Keep failures graceful and the displayed output short.\n";

    private StatuslineSetupAgent() {
    }

    /**
     * Return the hidden parent-agent instruction that launches the
     * statusline-setup subagent.
     *
     * @param description the delegated description (already trimmed by
     *                    the parent caller; this method JSON-encodes it
     *                    for safe embedding in the dispatch message)
     * @return the dispatch instruction
     */
    public static String buildStatuslineSetupDispatch(String description) {
        // Description is JSON-encoded so the resulting dispatch line can be
        // safely embedded into the agent prompt without breaking JSON
        // quoting rules.
        String escaped;
        try {
            escaped = new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(description == null ? "" : description.trim());
        } catch (Exception ex) {
            // Fall back to a minimal escape so the dispatch is still
            // readable; callers may surface this as a warning.
            escaped = "\"" + (description == null ? "" : description.trim()
                    .replace("\\", "\\\\").replace("\"", "\\\""))
                    + "\"";
        }
        return "Invoke `task_tool` exactly once with `subagent_type` set to "
                + "`" + STATUSLINE_SETUP_AGENT_TYPE + "` and `task_description` set to " + escaped + ". "
                + "Do not configure the status line in the parent agent. Wait for the subagent result, "
                + "then relay its result or question to the user.";
    }

    /**
     * Build the runtime config registered with {@code SubagentRail}.
     *
     * @param model         the resolved model instance
     * @param workspace     workspace path or {@code Workspace} handle
     * @param sysOperation  optional {@code SysOperation} from the host
     * @param language      preferred response language
     * @param maxIterations iteration cap (defaults to
     *                      {@link #DEFAULT_STATUSLINE_SETUP_MAX_ITERATIONS})
     * @return the assembled {@link SubAgentConfig}
     */
    public static SubAgentConfig buildStatuslineSetupAgentConfig(Object model,
                                                                  Object workspace,
                                                                  Object sysOperation,
                                                                  String language,
                                                                  int maxIterations) {
        String lang = (language == null || language.isEmpty()) ? "en" : language;

        // Resolve the workspace: accept either a Workspace instance or a
        // path string. Path strings are wrapped so the SubAgentConfig
        // holds a Workspace throughout.
        Workspace ws;
        if (workspace instanceof Workspace) {
            ws = (Workspace) workspace;
        } else if (workspace instanceof String) {
            ws = new Workspace();
            // Workspace has no public setter on JDK 21; reflect the
            // rootPath field so the runtime sees the configured path.
            setWorkspaceRootPath(ws, (String) workspace);
        } else if (workspace == null) {
            ws = new Workspace();
            setWorkspaceRootPath(ws, "./");
        } else {
            throw new IllegalArgumentException(
                    "workspace must be a String path or a Workspace instance, got "
                            + workspace.getClass().getName());
        }

        AgentCard card = new AgentCard();
        card.setId("jiuwenswarm.statusline-setup");
        card.setName(STATUSLINE_SETUP_AGENT_TYPE);
        card.setDescription(STATUSLINE_SETUP_AGENT_DESCRIPTION);

        // The Java SubAgentConfig builder does not expose every Python
        // field (e.g. restrict_to_work_dir, add_general_purpose_agent).
        // Those two are routed through factoryKwargs which is
        // forwarded to the agent-core factory at creation time.
        Map<String, Object> factoryKwargs = new LinkedHashMap<>();
        factoryKwargs.put("auto_create_workspace", false);
        factoryKwargs.put("restrict_to_work_dir", false);
        factoryKwargs.put("add_general_purpose_agent", false);

        // SysOperation is optional: agents without a sandbox policy run
        // unrestricted. Mirror the Python signature where the caller
        // decides.
        com.openjiuwen.core.sysop.SysOperation sysop =
                (sysOperation instanceof com.openjiuwen.core.sysop.SysOperation)
                        ? (com.openjiuwen.core.sysop.SysOperation) sysOperation
                        : null;

        return SubAgentConfig.builder()
                .agentCard(card)
                .systemPrompt(STATUSLINE_SETUP_SYSTEM_PROMPT)
                .language(lang)
                .maxIterations(maxIterations)
                .isTaskLoopEnabled(false)
                .factoryKwargs(factoryKwargs)
                .metadata(java.util.Map.of())
                .tools(java.util.List.of())
                .rails(java.util.List.of(new SysOperationRail()))
                .mcps(java.util.List.of())
                .subagents(java.util.List.of())
                .skillDirectories(java.util.List.of())
                .skills(java.util.List.of())
                .enableSkillDiscovery(false)
                .model(model)
                .sysOperation(sysop)
                .workspacePath(ws.getRootPath())
                .build();
    }

    /**
     * Best-effort {@code workspace.rootPath} setter that survives the
     * absence of a public setter on {@code Workspace}. Reflection
     * keeps the file compiling while we wait for an upstream API
     * addition; the field is final-by-convention in agent-core 0.1.14
     * but the runtime reads the value lazily.
     */
    private static void setWorkspaceRootPath(Workspace ws, String rootPath) {
        try {
            java.lang.reflect.Field f = Workspace.class.getDeclaredField("rootPath");
            f.setAccessible(true);
            f.set(ws, rootPath);
        } catch (ReflectiveOperationException ex) {
            LOG.warn("could not set Workspace.rootPath via reflection: {}", ex.getMessage());
        }
    }

    /**
     * Convenience overload that uses {@link #DEFAULT_STATUSLINE_SETUP_MAX_ITERATIONS}.
     */
    public static SubAgentConfig buildStatuslineSetupAgentConfig(Object model,
                                                                 Object workspace,
                                                                 Object sysOperation,
                                                                 String language) {
        return buildStatuslineSetupAgentConfig(model, workspace, sysOperation,
                language, DEFAULT_STATUSLINE_SETUP_MAX_ITERATIONS);
    }
}

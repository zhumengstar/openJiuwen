/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.swarm.providers;

import com.openjiuwen.core.singleagent.rail.AgentCallbackEvent;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.swarm.agents.harness.common.prompt.PromptBuilder;
import com.openjiuwen.swarm.agents.harness.common.rails.ProjectMemoryRail;
import com.openjiuwen.swarm.agents.harness.common.rails.RuntimePromptRail;
import com.openjiuwen.swarm.agents.harness.common.rails.StructuredAskUserRail;
import com.openjiuwen.swarm.agents.harness.common.rails.interrupt.InterruptHelpers;
import com.openjiuwen.swarm.agents.harness.code.rails.CodeAgentModeRail;
import com.openjiuwen.swarm.agents.harness.code.rails.CodeTaskPlanningRail;
import com.openjiuwen.swarm.agents.harness.code.rails.PlanApprovalInterruptRail;
import com.openjiuwen.swarm.agents.harness.work.rails.WorkAgentModeRail;
import com.openjiuwen.swarm.agents.harness.common.rails.hooks.UserHookRail;
import com.openjiuwen.swarm.agents.swarm.SwarmBuildContext;
import com.openjiuwen.swarm.common.CronSession;
import com.openjiuwen.swarm.common.HooksConfig;
import com.openjiuwen.swarm.common.ModeMatrix;
import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Config-sourced code-mode rail providers for swarm team assembly.
 *
 * <p>Java translation of
 * {@code jiuwenswarm/agents/swarm/providers/code_rails.py}.
 *
 * <p>Each code (code.team / team.plan.code) member rail is declared as a
 * {@code swarm.code_*} factory resolved during {@code spec.build()}. The
 * factories mirror the construction in {@code interface_code.py::_build_*_rail}
 * but read everything from the build context (config / project_dir / workspace)
 * instead of a live adapter, so code members are assembled purely
 * declaratively — no {@code configure_team_member_agent}, no post-build /
 * {@code rail.init} imperative mounting.
 *
 * <p>The {@code CodingMemoryRail} instance is stashed on {@code ctx.extras} so
 * the code_agent sub-agent can share it: {@code DeepAgentSpec.build} builds rails
 * before sub-agents under the same {@code build_ctx} (whose {@code extras} is
 * one shared dict). See {@link CodeSubagents}.
 *
 * <p>Heavy / adapter-coupled symbols ({@code create_coding_memory_rail},
 * {@code JiuwenAgentModeRail}, {@code CodeAgentRail}) are resolved lazily inside
 * the factories to avoid pulling the code adapter at class load. Because Java
 * has no deferred import, these are guarded behind {@link #loadCodingMemoryRail}
 * / {@link #loadCodeAgentRail} helpers that return {@code null} with an SLF4J
 * warning until the adapter is translated (risk 9).
 *
 * <p><b>Risk 9:</b> the Python module uses openjiuwen's
 * {@code @harness_element} decorator and manifest catalog APIs
 * ({@code ConstructionInput}, {@code context_field}, {@code param_field},
 * {@code ElementKind}, {@code harness_element},
 * {@code register_from_catalog}, {@code register_rail_provider},
 * {@code register_build_context_factory}) which do NOT exist in agent-core-java
 * yet. Provider name constants are preserved; the
 * {@code ConstructionInput} dataclasses become plain POJO classes with a static
 * {@code resolve(params, ctx)} method; the {@code @harness_element} factory
 * functions become static builder methods. No registration catalog is wired.
 *
 * @since 0.2.5
 */
public final class CodeRails {

    private static final Logger log = LoggerFactory.getLogger(CodeRails.class);

    private CodeRails() {
    }

    // ------------------------------------------------------------------
    // Provider name constants; namespaced under the shared "swarm." prefix.
    // ------------------------------------------------------------------

    public static final String CODE_RUNTIME_PROMPT = "swarm.code_runtime_prompt";
    public static final String CODE_PROJECT_MEMORY = "swarm.code_project_memory";
    public static final String PERMISSION_INTERRUPT = "swarm.permission_interrupt";
    public static final String CODE_CODING_MEMORY = "swarm.code_coding_memory";
    public static final String CODE_AGENT_MODE = "swarm.code_agent_mode";
    public static final String TEAM_PLAN_APPROVAL = "swarm.team_plan_approval";
    public static final String STRUCTURED_ASK_USER = "swarm.structured_ask_user";
    public static final String CODE_TASK_PLANNING = "swarm.code_task_planning";
    public static final String CODE_AGENT_RAIL = "swarm.code_agent_rail";
    public static final String USER_HOOKS = "swarm.user_hooks";

    /**
     * Key under {@code ctx.extras} where the main agent's CodingMemoryRail is
     * published for the code_agent sub-agent to reuse the same instance.
     */
    public static final String CODING_MEMORY_EXTRAS_KEY = "_coding_memory_rail";

    // ------------------------------------------------------------------
    // Team-plan exit notifications (English / Chinese)
    // ------------------------------------------------------------------

    static final String TEAM_PLAN_EXIT_NOTIFICATION_EN = ""
            + "<system-reminder>\n"
            + "The user approved the team plan. Continue as the Team Leader inside the\n"
            + "team runtime. Do not implement directly as a single code agent. Start the\n"
            + "approved team workflow with team tools such as build_team, create_task,\n"
            + "spawn_teammate, and send_message.\n"
            + "</system-reminder>";

    static final String TEAM_PLAN_EXIT_NOTIFICATION_CN = ""
            + "<system-reminder>\n"
            + "用户已批准团队计划。请继续作为 Team Leader 工作，不要由 Leader 独自完成全部任务。\n"
            + "立即使用 build_team、create_task、spawn_teammate、send_message 等 Team 工具启动并分派\n"
            + "已批准的团队工作流。\n"
            + "</system-reminder>";

    // ==================================================================
    // Helpers (module-level functions → static methods)
    // ==================================================================

    /**
     * Return whether this build context is a normal/code Team Plan leader.
     *
     * @param ctx the per-member build context
     * @return whether this build context is a normal/code Team Plan leader
     */
    public static boolean isTeamPlanLeader(SwarmBuildContext ctx) {
        return ModeMatrix.isTeamPlanMode(ctx.getMode()) && "leader".equals(ctx.getRole());
    }

    /**
     * Resolve the code member's runtime-prompt language.
     *
     * <p>Code mode is English-only except the team.plan.code leader, which uses
     * the configured preferred language (mirrors the legacy
     * {@code force_english_runtime_prompt} / {@code team_plan_runtime_language}
     * handling).
     *
     * @param ctx the per-member build context
     * @return the resolved language code ("en" or the configured preferred language)
     */
    public static String codeRuntimeLanguage(SwarmBuildContext ctx) {
        if (isTeamPlanLeader(ctx)) {
            return PromptBuilder.resolveLanguage(
                    strConfigPref(ctx, "zh"));
        }
        return "en";
    }

    /**
     * Resolve the StructuredAskUserRail language for team/code profiles.
     *
     * @param ctx the per-member build context
     * @return the resolved language code
     */
    public static String structuredAskUserLanguage(SwarmBuildContext ctx) {
        if ("leader".equals(ctx.getRole())
                && ("team".equals(ctx.getMode()) || ModeMatrix.isTeamPlanMode(ctx.getMode()))) {
            return PromptBuilder.resolveLanguage(strConfigPref(ctx, "zh"));
        }
        return codeRuntimeLanguage(ctx);
    }

    /**
     * Resolve the code project directory from the build context.
     *
     * @param ctx the per-member build context
     * @return the resolved project directory, falling back to the workspace root
     *         or {@code ./}
     */
    public static String projectDir(SwarmBuildContext ctx) {
        String workspaceRoot = workspaceRoot(ctx);
        String projDir = ctx.getProjectDir();
        if (projDir != null && !projDir.isEmpty()) {
            return projDir;
        }
        if (workspaceRoot != null && !workspaceRoot.isEmpty()) {
            return workspaceRoot;
        }
        return "./";
    }

    /**
     * Resolve the member workspace root path (null when absent).
     *
     * @param ctx the per-member build context
     * @return the workspace root path, or null when absent
     */
    public static String workspaceRoot(SwarmBuildContext ctx) {
        return readWorkspaceRootPath(ctx.getWorkspace());
    }

    /**
     * Resolve the CodeAgentRail workspace dir (workspace root or project dir).
     *
     * @param ctx the per-member build context
     * @return the resolved workspace dir
     */
    public static String codeAgentWorkspaceDir(SwarmBuildContext ctx) {
        String root = workspaceRoot(ctx);
        if (root != null && !root.isEmpty()) {
            return root;
        }
        return projectDir(ctx);
    }

    // ==================================================================
    // Construction inputs (Python ConstructionInput → plain POJO + resolve)
    // ==================================================================

    /**
     * Construction inputs for the code runtime prompt rail.
     *
     * <p>Translation of the Python {@code ConstructionInput} dataclass. Field
     * resolution mirrors {@code context_field} (from the build context) with
     * the documented defaults.
     */
    public static final class CodeRuntimePromptInput {
        /** Code runtime language (English, or plan-leader preferred language). */
        private String language = "en";
        /** Resolved channel key. */
        private String channel = "default";
        /** Resolved user project directory. */
        private String projectDir;

        public String getLanguage() { return language; }
        public String getChannel() { return channel; }
        public String getProjectDir() { return projectDir; }

        /**
         * Resolve the input fields from provider params and the build context.
         *
         * @param params provider params (unused; kept for the provider contract)
         * @param ctx    the per-member build context
         * @return the resolved input
         */
        public static CodeRuntimePromptInput resolve(Map<String, Object> params, SwarmBuildContext ctx) {
            CodeRuntimePromptInput inp = new CodeRuntimePromptInput();
            inp.language = codeRuntimeLanguage(ctx);
            inp.channel = strOr(ctx.getChannel(), "default");
            inp.projectDir = projectDir(ctx);
            return inp;
        }
    }

    /**
     * Construction inputs for the code project-memory rail.
     */
    public static final class CodeProjectMemoryInput {
        /** Project root scanned for memory files. */
        private String projectDir = "./";
        /** Code runtime language. */
        private String language = "en";
        /** Extra memory directories from config (react.project_memory) or env. */
        private List<String> additionalDirectories = new ArrayList<>();

        public String getProjectDir() { return projectDir; }
        public String getLanguage() { return language; }
        public List<String> getAdditionalDirectories() { return additionalDirectories; }

        /**
         * Resolve the input fields from provider params and the build context.
         *
         * @param params provider params (may carry {@code additional_directories})
         * @param ctx    the per-member build context
         * @return the resolved input
         */
        @SuppressWarnings("unchecked")
        public static CodeProjectMemoryInput resolve(Map<String, Object> params, SwarmBuildContext ctx) {
            CodeProjectMemoryInput inp = new CodeProjectMemoryInput();
            inp.projectDir = projectDir(ctx);
            inp.language = codeRuntimeLanguage(ctx);
            if (params != null) {
                Object ads = params.get("additional_directories");
                if (ads instanceof List<?> list) {
                    List<String> dirs = new ArrayList<>();
                    for (Object item : list) {
                        if (item != null) {
                            dirs.add(String.valueOf(item));
                        }
                    }
                    inp.additionalDirectories = dirs;
                }
            }
            return inp;
        }
    }

    /**
     * Construction inputs for the permission-interrupt rail.
     */
    public static final class PermissionInterruptInput {
        /** Permission settings (enabled / tools / rules) from config.permissions. */
        private Map<String, Object> permissionsConfig = new LinkedHashMap<>();
        /** Model name from config models.default (drives permission policy). */
        private String modelName = "gpt-4";
        /** Directories the client declared as trusted for this request. */
        private List<String> trustedDirs;

        public Map<String, Object> getPermissionsConfig() { return permissionsConfig; }
        public String getModelName() { return modelName; }
        public List<String> getTrustedDirs() { return trustedDirs; }

        /**
         * Resolve the input fields from provider params and the build context.
         *
         * @param params provider params (carries {@code permissions_config},
         *              {@code model_name})
         * @param ctx    the per-member build context
         * @return the resolved input
         */
        @SuppressWarnings("unchecked")
        public static PermissionInterruptInput resolve(Map<String, Object> params, SwarmBuildContext ctx) {
            PermissionInterruptInput inp = new PermissionInterruptInput();
            if (params == null) {
                params = new LinkedHashMap<>();
            }
            Object pc = params.get("permissions_config");
            if (pc instanceof Map<?, ?> m) {
                inp.permissionsConfig = new LinkedHashMap<>((Map<String, Object>) (Map<String, ?>) m);
            }
            Object mn = params.get("model_name");
            if (mn != null && !mn.toString().isEmpty()) {
                inp.modelName = mn.toString();
            }
            inp.trustedDirs = ctx.getTrustedDirs();
            return inp;
        }
    }

    /**
     * Construction inputs for the coding-memory rail.
     */
    public static final class CodeCodingMemoryInput {
        /** Code project directory. */
        private String projectDir;
        /** Member workspace root (defaults to ./ when absent). */
        private String workspaceRoot;
        /** Embedding config (api key / base url / model) from config.embed. */
        private Map<String, Object> embedConfig = new LinkedHashMap<>();

        public String getProjectDir() { return projectDir; }
        public String getWorkspaceRoot() { return workspaceRoot; }
        public Map<String, Object> getEmbedConfig() { return embedConfig; }

        /**
         * Resolve the input fields from provider params and the build context.
         *
         * @param params provider params (carries {@code embed_config})
         * @param ctx    the per-member build context
         * @return the resolved input
         */
        @SuppressWarnings("unchecked")
        public static CodeCodingMemoryInput resolve(Map<String, Object> params, SwarmBuildContext ctx) {
            CodeCodingMemoryInput inp = new CodeCodingMemoryInput();
            inp.projectDir = projectDir(ctx);
            inp.workspaceRoot = workspaceRoot(ctx);
            if (params != null) {
                Object ec = params.get("embed_config");
                if (ec instanceof Map<?, ?> m) {
                    inp.embedConfig = new LinkedHashMap<>((Map<String, Object>) (Map<String, ?>) m);
                }
            }
            return inp;
        }
    }

    /**
     * Construction inputs for the structured ask-user rail.
     */
    public static final class StructuredAskUserInput {
        /** Structured ask-user language. */
        private String language = "en";

        public String getLanguage() { return language; }

        /**
         * Resolve the input fields from provider params and the build context.
         *
         * @param params provider params (unused; kept for the provider contract)
         * @param ctx    the per-member build context
         * @return the resolved input
         */
        public static StructuredAskUserInput resolve(Map<String, Object> params, SwarmBuildContext ctx) {
            StructuredAskUserInput inp = new StructuredAskUserInput();
            inp.language = structuredAskUserLanguage(ctx);
            return inp;
        }
    }

    /**
     * Construction inputs for the CodeAgentRail.
     */
    public static final class CodeAgentRailInput {
        /** Workspace dir for /agents custom agents (workspace root or project dir). */
        private String workspaceDir = "./";

        public String getWorkspaceDir() { return workspaceDir; }

        /**
         * Resolve the input fields from provider params and the build context.
         *
         * @param params provider params (unused; kept for the provider contract)
         * @param ctx    the per-member build context
         * @return the resolved input
         */
        public static CodeAgentRailInput resolve(Map<String, Object> params, SwarmBuildContext ctx) {
            CodeAgentRailInput inp = new CodeAgentRailInput();
            inp.workspaceDir = codeAgentWorkspaceDir(ctx);
            return inp;
        }
    }

    /**
     * Construction inputs for the user-hook rail.
     */
    public static final class UserHooksInput {
        /** User hooks config section (config.hooks); built when it declares events. */
        private Map<String, Object> hooksSection = new LinkedHashMap<>();

        public Map<String, Object> getHooksSection() { return hooksSection; }

        /**
         * Resolve the input fields from provider params and the build context.
         *
         * @param params provider params (carries {@code hooks_section})
         * @param ctx    the per-member build context (unused)
         * @return the resolved input
         */
        @SuppressWarnings("unchecked")
        public static UserHooksInput resolve(Map<String, Object> params, SwarmBuildContext ctx) {
            UserHooksInput inp = new UserHooksInput();
            if (params != null) {
                Object hs = params.get("hooks_section");
                if (hs instanceof Map<?, ?> m) {
                    inp.hooksSection = new LinkedHashMap<>((Map<String, Object>) (Map<String, ?>) m);
                }
            }
            return inp;
        }
    }

    // ==================================================================
    // _TeamPlanPermissionInterruptRail — wrapper rail (risk 9 stub)
    // ==================================================================

    /**
     * Delegate permission checks while letting plan approval own exit_plan_mode.
     *
     * <p>Translation of the Python {@code _TeamPlanPermissionInterruptRail}.
     *
     * <p><b>Risk 9:</b> the wrapped {@code PermissionInterruptRail} built by
     * {@link InterruptHelpers#buildPermissionRail} is currently a no-op stub
     * (returns {@code null}), so this wrapper is also a no-op until the real
     * permission rail is wired in agent-core-java. It preserves the delegation
     * shape (priority passthrough, before_tool_call skipping exit_plan_mode) so
     * wiring is a drop-in once the wrapped rail is non-null.
     */
    public static final class TeamPlanPermissionInterruptRail extends DeepAgentRail {
        private final Object wrapped;
        private final int priority;

        public TeamPlanPermissionInterruptRail(Object wrapped) {
            this.wrapped = wrapped;
            this.priority = readPriority(wrapped, 90);
        }

        public Object getWrapped() { return wrapped; }

        @Override
        public int priority() {
            return priority;
        }

        @Override
        public int getPriority() {
            return priority;
        }

        @Override
        public void init(Object agent) {
            super.init(agent);
            invokeVoid(wrapped, "init", agent);
        }

        @Override
        public void uninit(Object agent) {
            super.uninit(agent);
            invokeVoid(wrapped, "uninit", agent);
        }

        /**
         * Build the callback map: copy the wrapped rail's callbacks and replace
         * {@code BEFORE_TOOL_CALL} with this wrapper's filtering version.
         */
        @Override
        public Map<AgentCallbackEvent, com.openjiuwen.core.singleagent.rail.AgentCallback>
                getCallbacks() {
            Map<AgentCallbackEvent, com.openjiuwen.core.singleagent.rail.AgentCallback> callbacks;
            try {
                Object raw = invoke(wrapped, "getCallbacks");
                if (raw instanceof Map<?, ?> m) {
                    @SuppressWarnings({"unchecked", "rawtypes"})
                    Map<AgentCallbackEvent, com.openjiuwen.core.singleagent.rail.AgentCallback> cast =
                            (Map) m;
                    callbacks = new LinkedHashMap<>(cast);
                } else {
                    callbacks = new LinkedHashMap<>();
                }
            } catch (Exception exc) {
                log.debug("[TeamPlanPermissionInterruptRail] getCallbacks failed: {}",
                        exc.toString());
                callbacks = new LinkedHashMap<>();
            }
            if (callbacks.containsKey(AgentCallbackEvent.BEFORE_TOOL_CALL)) {
                callbacks.put(AgentCallbackEvent.BEFORE_TOOL_CALL,
                        ctx -> {
                            this.beforeToolCall(ctx);
                            return java.util.concurrent.CompletableFuture.completedStage(null);
                        });
            }
            return callbacks;
        }

        /**
         * Skip {@code exit_plan_mode}; delegate everything else to the wrapped
         * rail's {@code beforeToolCall}.
         */
        @Override
        public void beforeToolCall(com.openjiuwen.core.singleagent.rail.AgentCallbackContext ctx) {
            String toolName = readToolName(ctx);
            if ("exit_plan_mode".equals(toolName)) {
                return;
            }
            invokeVoid(wrapped, "beforeToolCall", ctx);
        }
    }

    // ==================================================================
    // Provider builders (Python @harness_element functions → static methods)
    // ==================================================================

    /**
     * Build the code RuntimePromptRail (English, or configured lang for plan
     * leader).
     *
     * @param params provider params (unused; kept for the provider contract)
     * @param ctx    the per-member build context
     * @return the {@link RuntimePromptRail}, or null when creation fails
     */
    public static RuntimePromptRail buildCodeRuntimePrompt(Map<String, Object> params, SwarmBuildContext ctx) {
        try {
            CodeRuntimePromptInput inp = CodeRuntimePromptInput.resolve(params, ctx);
            RuntimePromptRail rail = new RuntimePromptRail(inp.getLanguage(), inp.getChannel());
            // Code-team members need the same per-request runtime binding as the
            // regular team profile; otherwise mode falls back to "unknown".
            rail.setMode(ctx.getMode());
            rail.setSessionId(ctx.getSessionId());
            rail.setRuntimePaths(inp.getProjectDir(), inp.getProjectDir(), inp.getProjectDir());
            return rail;
        } catch (Exception exc) {
            log.warn("[swarm.code_runtime_prompt] create failed: {}", exc.toString(), exc);
            return null;
        }
    }

    /**
     * Build ProjectMemoryRail (auto-loads JIUWENSWARM.md / CLAUDE.md etc.).
     *
     * @param params provider params (may carry {@code additional_directories})
     * @param ctx    the per-member build context
     * @return the {@link ProjectMemoryRail}, or null when creation fails
     */
    public static ProjectMemoryRail buildCodeProjectMemory(Map<String, Object> params, SwarmBuildContext ctx) {
        try {
            CodeProjectMemoryInput inp = CodeProjectMemoryInput.resolve(params, ctx);
            return new ProjectMemoryRail(
                    inp.getProjectDir(),
                    inp.getLanguage(),
                    60_000,
                    inp.getAdditionalDirectories());
        } catch (Exception exc) {
            log.warn("[swarm.code_project_memory] create failed: {}", exc.toString(), exc);
            return null;
        }
    }

    /**
     * Build PermissionInterruptRail (null unless {@code permissions.enabled} in
     * config).
     *
     * @param params provider params (carries {@code permissions_config},
     *              {@code model_name})
     * @param ctx    the per-member build context
     * @return the permission rail (possibly wrapped), or null
     */
    public static Object buildPermissionInterrupt(Map<String, Object> params, SwarmBuildContext ctx) {
        try {
            if (CronSession.isCronExecutionSession(ctx.getSessionId())) {
                return null;
            }
            PermissionInterruptInput inp = PermissionInterruptInput.resolve(params, ctx);
            Map<String, Object> railConfig = new LinkedHashMap<>();
            railConfig.put("permissions", inp.getPermissionsConfig());
            Object rail = InterruptHelpers.buildPermissionRail(
                    railConfig, null, inp.getModelName());
            if (rail != null && inp.getTrustedDirs() != null) {
                // Mirrors the single agent: trusted subtrees count as internal, so
                // the external_directory check skips ask/deny inside them.
                invokeVoid(rail, "setTrustedDirs", inp.getTrustedDirs());
            }
            if (rail != null && isTeamPlanLeader(ctx)) {
                return new TeamPlanPermissionInterruptRail(rail);
            }
            return rail;
        } catch (Exception exc) {
            log.warn("[swarm.permission_interrupt] create failed: {}", exc.toString(), exc);
            return null;
        }
    }

    /**
     * Build CodingMemoryRail and publish it on {@code ctx.extras} for code_agent
     * reuse.
     *
     * <p><b>Risk 9:</b> {@code create_coding_memory_rail} lives in the
     * not-yet-translated
     * {@code jiuwenswarm.server.runtime.agent_adapter.interface_code}. Until it
     * lands, this builder logs a warning and returns null without publishing to
     * {@code ctx.extras}.
     *
     * @param params provider params (carries {@code embed_config})
     * @param ctx    the per-member build context
     * @return the CodingMemoryRail, or null when creation fails / is stubbed
     */
    public static Object buildCodeCodingMemory(Map<String, Object> params, SwarmBuildContext ctx) {
        try {
            CodeCodingMemoryInput inp = CodeCodingMemoryInput.resolve(params, ctx);
            String workspaceRoot = strOr(inp.getWorkspaceRoot(), "./");
            String effectiveProjectDir = strOr(inp.getProjectDir(), workspaceRoot);
            // The build workspace identifies the project. Persistent Coding Memory
            // belongs to the agent-owned system workspace instead.
            String agentWorkspaceDir = Paths.getAgentWorkspaceDir().toString();
            Object rail = loadCodingMemoryRail(
                    effectiveProjectDir, agentWorkspaceDir, inp.getEmbedConfig());
            if (rail == null) {
                log.warn("[swarm.code_coding_memory] create_coding_memory_rail not available "
                        + "in Java — rail is a no-op (risk 9)");
                return null;
            }
            // Share the instance with the code_agent sub-agent via the build context.
            ctx.getExtras().put(CODING_MEMORY_EXTRAS_KEY, rail);
            return rail;
        } catch (Exception exc) {
            log.warn("[swarm.code_coding_memory] create failed: {}", exc.toString(), exc);
            return null;
        }
    }

    /**
     * Build one profile-aware plan rail for code or normal Team Plan contexts.
     *
     * @param params provider params (unused; kept for the provider contract)
     * @param ctx    the per-member build context
     * @return the mode rail, or null when not applicable / creation fails
     */
    public static Object buildCodeAgentMode(Map<String, Object> params, SwarmBuildContext ctx) {
        try {
            if (ModeMatrix.TEAM_PLAN_NORMAL_MODE.equals(ctx.getMode()) && "leader".equals(ctx.getRole())) {
                String language = PromptBuilder.resolveLanguage(strConfigPref(ctx, "zh"));
                String notification = "en".equals(language)
                        ? TEAM_PLAN_EXIT_NOTIFICATION_EN
                        : TEAM_PLAN_EXIT_NOTIFICATION_CN;
                return new WorkAgentModeRail(language, null, notification);
            }
            if (!ModeMatrix.isCodeProfileMode(ctx.getMode())) {
                return null;
            }
            String exitNotification = isTeamPlanLeader(ctx)
                    ? TEAM_PLAN_EXIT_NOTIFICATION_EN
                    : null;
            Set<String> allowedTools = new java.util.LinkedHashSet<>(Arrays.asList(
                    "enter_plan_mode",
                    "exit_plan_mode",
                    "ask_user",
                    "task_tool",
                    "read_file",
                    "grep",
                    "list_files",
                    "glob",
                    "bash",
                    "write_file",
                    "edit_file"));
            CodeAgentModeRail rail = new CodeAgentModeRail(allowedTools);
            // Risk 9: the Python CodeAgentModeRail constructor also accepts
            // plan_mode_system_note, enter_plan_instructions, and
            // exit_plan_notification. The Java CodeAgentModeRail does not expose
            // setters for these; surface the configuration via a warning so it
            // is visible until the real rail lands.
            if (exitNotification != null) {
                log.warn("[swarm.code_agent_mode] CodeAgentModeRail does not expose "
                                + "exit_plan_notification (risk 9): notification present={}",
                        !exitNotification.isEmpty());
            }
            log.warn("[swarm.code_agent_mode] plan_mode_system_note / enter_plan_instructions "
                    + "not wired (risk 9): interface_code symbols not translated");
            return rail;
        } catch (Exception exc) {
            log.warn("[swarm.code_agent_mode] create failed: {}", exc.toString(), exc);
            return null;
        }
    }

    /**
     * Build the Team Plan leader approval rail for {@code exit_plan_mode}.
     *
     * @param params provider params (unused; kept for the provider contract)
     * @param ctx    the per-member build context
     * @return the {@link PlanApprovalInterruptRail}, or null when not a leader /
     *         creation fails
     */
    public static PlanApprovalInterruptRail buildTeamPlanApproval(
            Map<String, Object> params, SwarmBuildContext ctx) {
        try {
            if (!isTeamPlanLeader(ctx)) {
                return null;
            }
            return new PlanApprovalInterruptRail();
        } catch (Exception exc) {
            log.warn("[swarm.team_plan_approval] create failed: {}", exc.toString(), exc);
            return null;
        }
    }

    /**
     * Build the StructuredAskUserRail in the code runtime language.
     *
     * @param params provider params (unused; kept for the provider contract)
     * @param ctx    the per-member build context
     * @return the {@link StructuredAskUserRail}, or null when user interaction is
     *         unsupported / creation fails
     */
    public static StructuredAskUserRail buildStructuredAskUser(
            Map<String, Object> params, SwarmBuildContext ctx) {
        try {
            if (ctx.getRequestMetadata() != null
                    && Boolean.FALSE.equals(ctx.getRequestMetadata().get("supports_user_interaction"))) {
                return null;
            }
            StructuredAskUserInput inp = StructuredAskUserInput.resolve(params, ctx);
            return new StructuredAskUserRail(inp.getLanguage());
        } catch (Exception exc) {
            log.warn("[swarm.structured_ask_user] create failed: {}", exc.toString(), exc);
            return null;
        }
    }

    /**
     * Build the code-specific task planning rail (CC-aligned todo tools).
     *
     * @param params provider params (unused; kept for the provider contract)
     * @param ctx    the per-member build context (unused)
     * @return the {@link CodeTaskPlanningRail}, or null when creation fails
     */
    public static CodeTaskPlanningRail buildCodeTaskPlanning(Map<String, Object> params, SwarmBuildContext ctx) {
        try {
            return new CodeTaskPlanningRail();
        } catch (Exception exc) {
            log.warn("[swarm.code_task_planning] create failed: {}", exc.toString(), exc);
            return null;
        }
    }

    /**
     * Build CodeAgentRail (manages /agents custom agents) rooted at the workspace.
     *
     * <p><b>Risk 9:</b> {@code CodeAgentRail} lives in the not-yet-translated
     * {@code jiuwenswarm.server.runtime.agent_adapter.code_agent_rail}. Until it
     * lands, this builder logs a warning and returns null.
     *
     * @param params provider params (unused; kept for the provider contract)
     * @param ctx    the per-member build context
     * @return the CodeAgentRail, or null when creation fails / is stubbed
     */
    public static Object buildCodeAgentRail(Map<String, Object> params, SwarmBuildContext ctx) {
        try {
            CodeAgentRailInput inp = CodeAgentRailInput.resolve(params, ctx);
            return loadCodeAgentRail(inp.getWorkspaceDir());
        } catch (Exception exc) {
            log.warn("[swarm.code_agent_rail] create failed: {}", exc.toString(), exc);
            return null;
        }
    }

    /**
     * Build UserHookRail from {@code config.hooks} (null when no events are
     * configured).
     *
     * @param params provider params (carries {@code hooks_section})
     * @param ctx    the per-member build context (unused)
     * @return the UserHookRail, or null when no events are configured
     */
    @SuppressWarnings("unchecked")
    public static Object buildUserHooks(Map<String, Object> params, SwarmBuildContext ctx) {
        try {
            UserHooksInput inp = UserHooksInput.resolve(params, ctx);
            Map<String, Object> hooksBase = new LinkedHashMap<>();
            hooksBase.put("hooks", inp.getHooksSection());
            HooksConfig.Config hooksConfig = HooksConfig.loadHooksConfig(hooksBase);
            if (hooksConfig != null && hooksConfig.events() != null && !hooksConfig.events().isEmpty()) {
                return loadUserHookRail(hooksConfig);
            }
            return null;
        } catch (Exception exc) {
            log.warn("[swarm.user_hooks] create failed: {}", exc.toString(), exc);
            return null;
        }
    }

    // ==================================================================
    // Risk 9 stubs for adapter-coupled symbols (lazy imports in Python)
    // ==================================================================

    /**
     * Resolve {@code create_coding_memory_rail} from the not-yet-translated
     * {@code interface_code} adapter module.
     *
     * <p>Risk 9: returns null with a warning until the adapter is translated.
     *
     * @param projectDir         resolved project directory
     * @param agentWorkspaceDir  agent-owned system workspace directory
     * @param embedConfig        embedding config (api key / base url / model)
     * @return the CodingMemoryRail, or null when stubbed
     */
    private static Object loadCodingMemoryRail(
            String projectDir, String agentWorkspaceDir, Map<String, Object> embedConfig) {
        // TODO Risk 9: wire jiuwenswarm.server.runtime.agent_adapter.interface_code.create_coding_memory_rail
        //  once translated. The Python original builds a CodingMemoryRail rooted at
        //  the agent workspace, falling back to a memory provider when embedding
        //  config is incomplete.
        log.warn("[CodeRails] create_coding_memory_rail not available in Java (risk 9): "
                        + "project_dir={}, agent_workspace_dir={}, embed_config={}",
                projectDir, agentWorkspaceDir, embedConfig == null ? "<null>" : "set");
        return null;
    }

    /**
     * Resolve {@code CodeAgentRail} from the not-yet-translated
     * {@code code_agent_rail} adapter module.
     *
     * <p>Risk 9: returns null with a warning until the adapter is translated.
     *
     * @param workspaceDir workspace dir for /agents custom agents
     * @return the CodeAgentRail, or null when stubbed
     */
    private static Object loadCodeAgentRail(String workspaceDir) {
        // TODO Risk 9: wire jiuwenswarm.server.runtime.agent_adapter.code_agent_rail.CodeAgentRail
        //  once translated. The Python original constructs CodeAgentRail(workspace_dir=...).
        log.warn("[CodeRails] CodeAgentRail not available in Java (risk 9): workspace_dir={}",
                workspaceDir);
        return null;
    }

    /**
     * Create the typed Agent Runtime user-hook bridge.
     *
     * @param hooksConfig resolved hooks
     * @return active user hook rail
     */
    private static Object loadUserHookRail(HooksConfig.Config hooksConfig) {
        return new UserHookRail(hooksConfig);
    }

    // ==================================================================
    // Private reflection / helper utilities
    // ==================================================================

    /**
     * Read the {@code preferred_language} entry from the build context config
     * (Python: {@code (ctx.config or {}).get("preferred_language", "zh")}).
     *
     * @param ctx       the per-member build context
     * @param fallback  fallback when config / key absent
     * @return the configured preferred language, or the fallback
     */
    private static String strConfigPref(SwarmBuildContext ctx, String fallback) {
        Map<String, Object> config = ctx.getConfig();
        if (config == null) {
            return fallback;
        }
        Object val = config.get("preferred_language");
        if (val == null || val.toString().isEmpty()) {
            return fallback;
        }
        return val.toString();
    }

    /**
     * Read the {@code root_path} / {@code rootPath} field from a workspace object
     * via reflection (Python: {@code getattr(ctx.workspace, "root_path", None)}).
     *
     * @param workspace the workspace object
     * @return the root path string, or null when absent
     */
    private static String readWorkspaceRootPath(Object workspace) {
        if (workspace == null) {
            return null;
        }
        for (String fieldName : new String[]{"root_path", "rootPath"}) {
            try {
                java.lang.reflect.Field field = workspace.getClass().getDeclaredField(fieldName);
                field.setAccessible(true);
                Object val = field.get(workspace);
                if (val != null) {
                    return val.toString();
                }
            } catch (NoSuchFieldException ignored) {
                // try the next candidate field name
            } catch (Exception exc) {
                log.debug("[CodeRails] readWorkspaceRootPath({}) failed: {}",
                        fieldName, exc.toString());
            }
        }
        return null;
    }

    /**
     * Read the {@code priority} field/property from a wrapped rail (Python:
     * {@code getattr(wrapped, "priority", 90)}).
     *
     * @param wrapped  the wrapped rail object
     * @param fallback fallback when absent / unreadable
     * @return the priority value
     */
    private static int readPriority(Object wrapped, int fallback) {
        if (wrapped == null) {
            return fallback;
        }
        // Try a no-arg getPriority() method first.
        try {
            java.lang.reflect.Method method = wrapped.getClass().getMethod("getPriority");
            Object val = method.invoke(wrapped);
            if (val instanceof Number n) {
                return n.intValue();
            }
        } catch (Exception ignored) {
            // fall through to field access
        }
        try {
            java.lang.reflect.Field field = wrapped.getClass().getDeclaredField("priority");
            field.setAccessible(true);
            Object val = field.get(wrapped);
            if (val instanceof Number n) {
                return n.intValue();
            }
        } catch (Exception ignored) {
            // fall through to default
        }
        return fallback;
    }

    /**
     * Read the {@code tool_name} from the callback context's inputs (Python:
     * {@code getattr(getattr(ctx, "inputs", None), "tool_name", "")}).
     *
     * @param ctx the callback context
     * @return the trimmed tool name, or empty string when absent
     */
    private static String readToolName(com.openjiuwen.core.singleagent.rail.AgentCallbackContext ctx) {
        if (ctx == null) {
            return "";
        }
        Object inputs = null;
        try {
            java.lang.reflect.Field field = ctx.getClass().getDeclaredField("inputs");
            field.setAccessible(true);
            inputs = field.get(ctx);
        } catch (Exception ignored) {
            // try getter
            try {
                java.lang.reflect.Method method = ctx.getClass().getMethod("getInputs");
                inputs = method.invoke(ctx);
            } catch (Exception ignored2) {
                return "";
            }
        }
        if (inputs == null) {
            return "";
        }
        for (String fieldName : new String[]{"tool_name", "toolName"}) {
            try {
                java.lang.reflect.Field field = inputs.getClass().getDeclaredField(fieldName);
                field.setAccessible(true);
                Object val = field.get(inputs);
                if (val != null) {
                    String s = val.toString().trim();
                    if (!s.isEmpty()) {
                        return s;
                    }
                }
            } catch (Exception ignored) {
                // try next candidate
            }
            try {
                java.lang.reflect.Method method = inputs.getClass().getMethod("getToolName");
                Object val = method.invoke(inputs);
                if (val != null) {
                    String s = val.toString().trim();
                    if (!s.isEmpty()) {
                        return s;
                    }
                }
            } catch (Exception ignored) {
                // try next candidate
            }
        }
        return "";
    }

    /**
     * Invoke a no-arg or single-arg void method on a target (Python
     * {@code getattr} + callable check).
     *
     * @param target    the target object
     * @param methodName the method name
     * @param arg       the single argument, or null for a no-arg call
     */
    private static void invokeVoid(Object target, String methodName, Object arg) {
        if (target == null) {
            return;
        }
        try {
            if (arg == null) {
                java.lang.reflect.Method method = target.getClass().getMethod(methodName);
                method.invoke(target);
            } else {
                for (java.lang.reflect.Method method : target.getClass().getMethods()) {
                    if (method.getName().equals(methodName) && method.getParameterCount() == 1) {
                        method.invoke(target, arg);
                        return;
                    }
                }
            }
        } catch (Exception exc) {
            log.debug("[CodeRails] invokeVoid({}.{}) failed: {}",
                    target.getClass().getSimpleName(), methodName, exc.toString());
        }
    }

    /**
     * Invoke a no-arg method on a target and return the result.
     *
     * @param target     the target object
     * @param methodName the method name
     * @return the result, or null when the method is absent / fails
     */
    private static Object invoke(Object target, String methodName) throws Exception {
        if (target == null) {
            return null;
        }
        java.lang.reflect.Method method = target.getClass().getMethod(methodName);
        return method.invoke(target);
    }

    /** Null-safe string fallback. */
    private static String strOr(String value, String fallback) {
        if (value == null || value.isEmpty()) {
            return fallback;
        }
        return value;
    }
}

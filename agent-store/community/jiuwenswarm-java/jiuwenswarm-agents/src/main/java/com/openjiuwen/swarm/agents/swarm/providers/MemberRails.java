/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.swarm.providers;

import com.openjiuwen.harness.rails.context_engineer.ContextProcessorRail;
import com.openjiuwen.swarm.agents.harness.common.plugins.RailManager;
import com.openjiuwen.swarm.agents.harness.common.rails.RuntimePromptRail;
import com.openjiuwen.swarm.agents.harness.common.rails.symphony.SymphonyOrchestrationRail;
import com.openjiuwen.swarm.agents.harness.common.tools.SkillRetrievalToolkit;
import com.openjiuwen.swarm.agents.harness.team.TeamRuntimeInheritance;
import com.openjiuwen.swarm.agents.harness.team.rails.TeamPermissionPolicyRail;
import com.openjiuwen.swarm.agents.harness.team.rails.TeamSkillLibraryReloadRail;
import com.openjiuwen.swarm.agents.harness.team.rails.TeamSkillStoragePolicyRail;
import com.openjiuwen.swarm.agents.harness.team.rails.TeamWorkspaceReportPathRail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Swarm member rail providers (config-sourced, per-member).
 *
 * <p>Java translation of {@code jiuwenswarm/agents/swarm/providers/member_rails.py}.
 *
 * <p>Each provider is a factory {@code factory(params, context) -> rail | list | null}
 * invoked by openjiuwen at build time with the per-member {@code SwarmBuildContext}.
 * Returning {@code null} / an empty list means "skip this rail for this member"
 * (config gate). Providers take precedence over same-named class registrations.
 *
 * <p>This mirrors the legacy {@code build_member_rails} runtime-prompt /
 * report-path / context-processor segments and the team manager plugin-rails
 * segment, but driven by the build context instead of imperatively threaded
 * dataclasses.
 *
 * <p>Risk 9: the Python module is built on openjiuwen's
 * {@code @harness_element} decorator and the {@code ConstructionInput} manifest
 * catalog APIs (see {@code openjiuwen.harness.manifest.inputs}), which do NOT
 * exist in agent-core-java yet. The translation preserves the provider name
 * constants and the per-provider construction-input models as plain POJOs with a
 * {@code resolve(params, context)} helper that reads param-sourced fields from
 * the params map and context-sourced fields via null-safe reflection getters
 * (the context is the not-yet-translated {@code SwarmBuildContext}, passed as
 * {@link Object}). The factory functions are translated in full where their
 * target rail exists in Java; builders whose dependencies are not yet
 * translated ({@code SkillRetrievalPromptRail} and
 * {@code ModelAnomalyDetectionRail}) remain explicitly unavailable. Team prompt
 * policy rails are concrete and mutate the current model request.
 */
public final class MemberRails {

    private static final Logger log = LoggerFactory.getLogger(MemberRails.class);

    private MemberRails() {
    }

    // ── Provider name constants (namespaced under "swarm.") ──────────────

    public static final String RUNTIME_PROMPT = "swarm.runtime_prompt";
    public static final String TEAM_SKILL_STORAGE_POLICY = "swarm.team_skill_storage_policy";
    // Renamed from ``swarm.team_shared_skill_link_refresh``: the rail behind the
    // name reloads Skill views instead of rebuilding a per-team link farm. Team
    // specs are rebuilt from the config source on every assembly, so no persisted
    // spec carries the old element name.
    public static final String TEAM_SKILL_LIBRARY_RELOAD = "swarm.team_skill_library_reload";
    public static final String TEAM_WORKSPACE_REPORT_PATH = "swarm.team_workspace_report_path";
    public static final String CONTEXT_PROCESSOR = "swarm.context_processor";
    public static final String MODEL_ANOMALY_DETECTION = "swarm.model_anomaly_detection";
    public static final String PLUGIN_RAILS = "swarm.plugin_rails";
    public static final String SKILL_RETRIEVAL_PROMPT = "swarm.skill_retrieval_prompt";
    public static final String SYMPHONY_ORCHESTRATION_PROMPT = "swarm.symphony_orchestration_prompt";

    public static final String TEAM_PERMISSION = "swarm.team_permission";
    public static final String TEAM_PERMISSION_POLICY = "swarm.team_permission_policy";

    // ── Context helpers ───────────────────────────────────────────────────

    /**
     * Resolve the member workspace root path from the build context.
     *
     * <p>Mirrors the Python {@code _workspace_root(ctx)}: reads {@code ctx.workspace}
     * and, when present, its {@code root_path} attribute. Returns {@code null}
     * when either is absent.
     *
     * @param ctx the per-member build context
     * @return the workspace root path, or {@code null}
     */
    private static String workspaceRoot(Object ctx) {
        Object workspace = getAttribute(ctx, "workspace");
        if (workspace == null) {
            return null;
        }
        Object rootPath = getAttribute(workspace, "root_path");
        return rootPath == null ? null : String.valueOf(rootPath);
    }

    // ==================================================================
    // Construction-input models
    //
    // Python's ConstructionInput subclasses declare param-sourced fields
    // (read from the params dict by key == field name) and context-sourced
    // fields (read via getattr(context, attr) or a resolver callable). The
    // @harness_element decorator + manifest catalog are not translated yet,
    // so each model is a plain POJO with a resolve(params, ctx) that replays
    // the same resolution: param fields come from the params map, context
    // fields come from null-safe reflection getters on the context object.
    // ==================================================================

    /**
     * Resolve param-sourced and context-sourced construction inputs.
     *
     * <p>Subclasses override {@link #read(Map, Object)} to populate their fields
     * from the params map and the build context, then return {@code this}.
     */
    public abstract static class ConstructionInput {

        /**
         * Populate this model's fields from the provider params and the build
         * context, applying the same defaults the Python {@code resolve()} does.
         *
         * @param params  the spec {@code params} / {@code factory_kwargs} map (may be null)
         * @param ctx     the per-member build context (may be null)
         * @return this, populated
         */
        protected abstract ConstructionInput read(Map<String, Object> params, Object ctx);

        /**
         * Resolve the model and return it populated.
         *
         * @param params the provider params map (may be null)
         * @param ctx    the per-member build context (may be null)
         * @return a populated instance
         */
        public final ConstructionInput resolve(Map<String, Object> params, Object ctx) {
            return read(params == null ? new LinkedHashMap<>() : params, ctx);
        }
    }

    // ── SkillRetrievalPromptInput ────────────────────────────────────────

    /** Construction inputs for the agentic skill retrieval prompt rail. */
    public static class SkillRetrievalPromptInput extends ConstructionInput {

        /** Global installed skills source directory (context-sourced). */
        private String globalSkillsDir;

        public String getGlobalSkillsDir() {
            return globalSkillsDir;
        }

        public void setGlobalSkillsDir(String globalSkillsDir) {
            this.globalSkillsDir = globalSkillsDir;
        }

        @Override
        protected SkillRetrievalPromptInput read(Map<String, Object> params, Object ctx) {
            this.globalSkillsDir = getStringAttr(ctx, "global_skills_dir");
            return this;
        }
    }

    // ── RuntimePromptInput ───────────────────────────────────────────────

    /** Construction inputs for the member runtime prompt rail. */
    public static class RuntimePromptInput extends ConstructionInput {

        /** Resolved member language code (context-sourced, default "cn"). */
        private String language = "cn";
        /** Resolved channel key (context-sourced, default "default"). */
        private String channel = "default";
        /** Resolved user project directory (seeds the TUI cwd policy). */
        private String projectDir;
        /** Current member workspace root (cwd fallback without a project). */
        private String memberWorkspaceRoot;
        /** Directories the client declared as trusted for this request. */
        private List<String> trustedDirs;

        public String getLanguage() {
            return language;
        }

        public void setLanguage(String language) {
            this.language = language;
        }

        public String getChannel() {
            return channel;
        }

        public void setChannel(String channel) {
            this.channel = channel;
        }

        public String getProjectDir() {
            return projectDir;
        }

        public void setProjectDir(String projectDir) {
            this.projectDir = projectDir;
        }

        public String getMemberWorkspaceRoot() {
            return memberWorkspaceRoot;
        }

        public void setMemberWorkspaceRoot(String memberWorkspaceRoot) {
            this.memberWorkspaceRoot = memberWorkspaceRoot;
        }

        public List<String> getTrustedDirs() {
            return trustedDirs;
        }

        public void setTrustedDirs(List<String> trustedDirs) {
            this.trustedDirs = trustedDirs;
        }

        @Override
        protected RuntimePromptInput read(Map<String, Object> params, Object ctx) {
            String lang = getStringAttr(ctx, "language");
            this.language = lang != null ? lang : "cn";
            String ch = getStringAttr(ctx, "channel");
            this.channel = ch != null ? ch : "default";
            this.projectDir = getStringAttr(ctx, "project_dir");
            this.memberWorkspaceRoot = workspaceRoot(ctx);
            this.trustedDirs = getStringListAttr(ctx, "trusted_dirs");
            return this;
        }
    }

    // ── TeamSkillStoragePolicyInput ──────────────────────────────────────

    /**
     * Construction inputs for the team skill storage policy rail.
     *
     * <p>Team-level paths only: the member's own workspace is per-member and the
     * team rail tells the member about it as part of its identity.
     */
    public static class TeamSkillStoragePolicyInput extends ConstructionInput {

        /** The one physical Skill library every member reads. */
        private String globalSkillsDir;
        /** Team shared workspace root. */
        private String teamWsRoot;
        /** Team {@code skills-visibility.json} path (declares visibility, never a Skill source). */
        private String teamSkillVisibilityPath;

        public String getGlobalSkillsDir() {
            return globalSkillsDir;
        }

        public void setGlobalSkillsDir(String globalSkillsDir) {
            this.globalSkillsDir = globalSkillsDir;
        }

        public String getTeamWsRoot() {
            return teamWsRoot;
        }

        public void setTeamWsRoot(String teamWsRoot) {
            this.teamWsRoot = teamWsRoot;
        }

        public String getTeamSkillVisibilityPath() {
            return teamSkillVisibilityPath;
        }

        public void setTeamSkillVisibilityPath(String teamSkillVisibilityPath) {
            this.teamSkillVisibilityPath = teamSkillVisibilityPath;
        }

        @Override
        protected TeamSkillStoragePolicyInput read(Map<String, Object> params, Object ctx) {
            this.globalSkillsDir = getStringAttr(ctx, "global_skills_dir");
            this.teamWsRoot = getStringAttr(ctx, "team_ws_root");
            this.teamSkillVisibilityPath = getStringAttr(ctx, "team_skill_visibility_path");
            return this;
        }
    }

    // ── TeamSkillLibraryReloadInput ──────────────────────────────────────

    /** Construction inputs for the Skill-library reload rail. */
    public static class TeamSkillLibraryReloadInput extends ConstructionInput {

        /** The one physical Skill library (gate; skipped when absent). */
        private String globalSkillsDir;

        public String getGlobalSkillsDir() {
            return globalSkillsDir;
        }

        public void setGlobalSkillsDir(String globalSkillsDir) {
            this.globalSkillsDir = globalSkillsDir;
        }

        @Override
        protected TeamSkillLibraryReloadInput read(Map<String, Object> params, Object ctx) {
            this.globalSkillsDir = getStringAttr(ctx, "global_skills_dir");
            return this;
        }
    }

    // ── TeamWorkspaceReportPathInput ─────────────────────────────────────

    /** Construction inputs for the team workspace report-path rail. */
    public static class TeamWorkspaceReportPathInput extends ConstructionInput {

        /** Team shared workspace root path (gate; skipped when absent). */
        private String teamWsRoot;
        /** User project root for final project deliverables. */
        private String projectDir;
        /** Team name (context-sourced, default ""). */
        private String teamId = "";
        /** Resolved member language code (context-sourced, default "cn"). */
        private String language = "cn";

        public String getTeamWsRoot() {
            return teamWsRoot;
        }

        public void setTeamWsRoot(String teamWsRoot) {
            this.teamWsRoot = teamWsRoot;
        }

        public String getProjectDir() {
            return projectDir;
        }

        public void setProjectDir(String projectDir) {
            this.projectDir = projectDir;
        }

        public String getTeamId() {
            return teamId;
        }

        public void setTeamId(String teamId) {
            this.teamId = teamId;
        }

        public String getLanguage() {
            return language;
        }

        public void setLanguage(String language) {
            this.language = language;
        }

        @Override
        protected TeamWorkspaceReportPathInput read(Map<String, Object> params, Object ctx) {
            this.teamWsRoot = getStringAttr(ctx, "team_ws_root");
            this.projectDir = getStringAttr(ctx, "project_dir");
            String tid = getStringAttr(ctx, "team_id");
            this.teamId = tid != null ? tid : "";
            String lang = getStringAttr(ctx, "language");
            this.language = lang != null ? lang : "cn";
            return this;
        }
    }

    // ── ContextProcessorInput ────────────────────────────────────────────

    /** Construction inputs for the context-compression rail. */
    public static class ContextProcessorInput extends ConstructionInput {

        /** Whether the context engine is enabled in config (gate). */
        private boolean contextEngineEnabled = true;
        /** Context-engine config (compressor sub-configs). */
        private Map<String, Object> contextEngineConfig = new LinkedHashMap<>();

        public boolean isContextEngineEnabled() {
            return contextEngineEnabled;
        }

        public void setContextEngineEnabled(boolean contextEngineEnabled) {
            this.contextEngineEnabled = contextEngineEnabled;
        }

        public Map<String, Object> getContextEngineConfig() {
            return contextEngineConfig;
        }

        public void setContextEngineConfig(Map<String, Object> contextEngineConfig) {
            this.contextEngineConfig = contextEngineConfig;
        }

        @Override
        @SuppressWarnings("unchecked")
        protected ContextProcessorInput read(Map<String, Object> params, Object ctx) {
            this.contextEngineEnabled = getBool(params, "context_engine_enabled", true);
            Object cfg = params.get("context_engine_config");
            if (cfg instanceof Map<?, ?> m) {
                Map<String, Object> typed = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    typed.put(String.valueOf(e.getKey()), e.getValue());
                }
                this.contextEngineConfig = typed;
            } else {
                this.contextEngineConfig = new LinkedHashMap<>();
            }
            return this;
        }
    }

    // ── ModelAnomalyDetectionInput ───────────────────────────────────────

    /** Construction inputs for the model-anomaly / tool-loop compact rail. */
    public static class ModelAnomalyDetectionInput extends ConstructionInput {

        /** {@code execution_guard.model_anomaly_detection_rail} section. */
        private Map<String, Object> railConfig = new LinkedHashMap<>();

        public Map<String, Object> getRailConfig() {
            return railConfig;
        }

        public void setRailConfig(Map<String, Object> railConfig) {
            this.railConfig = railConfig;
        }

        @Override
        @SuppressWarnings("unchecked")
        protected ModelAnomalyDetectionInput read(Map<String, Object> params, Object ctx) {
            Object cfg = params.get("rail_config");
            if (cfg instanceof Map<?, ?> m) {
                Map<String, Object> typed = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    typed.put(String.valueOf(e.getKey()), e.getValue());
                }
                this.railConfig = typed;
            } else {
                this.railConfig = new LinkedHashMap<>();
            }
            return this;
        }
    }

    // ── TeamPermissionPolicyInput ───────────────────────────────────────

    /** Construction inputs for the team permission policy prompt rail. */
    public static class TeamPermissionPolicyInput extends ConstructionInput {

        /**
         * Permission config dict used to generate permission rule descriptions via
         * {@code format_base_permissions_for_desc}.
         */
        private Map<String, Object> permissionsConfig = new LinkedHashMap<>();
        /** Resolved member language code (context-sourced, default "cn"). */
        private String language = "cn";

        public Map<String, Object> getPermissionsConfig() {
            return permissionsConfig;
        }

        public void setPermissionsConfig(Map<String, Object> permissionsConfig) {
            this.permissionsConfig = permissionsConfig;
        }

        public String getLanguage() {
            return language;
        }

        public void setLanguage(String language) {
            this.language = language;
        }

        @Override
        @SuppressWarnings("unchecked")
        protected TeamPermissionPolicyInput read(Map<String, Object> params, Object ctx) {
            Object cfg = params.get("permissions_config");
            if (cfg instanceof Map<?, ?> m) {
                Map<String, Object> typed = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    typed.put(String.valueOf(e.getKey()), e.getValue());
                }
                this.permissionsConfig = typed;
            } else {
                this.permissionsConfig = new LinkedHashMap<>();
            }
            String lang = getStringAttr(ctx, "language");
            this.language = lang != null ? lang : "cn";
            return this;
        }
    }

    // ── TeamPermissionInput ─────────────────────────────────────────────

    /** Construction inputs for the team permission rail. */
    public static class TeamPermissionInput extends ConstructionInput {

        /**
         * Full permission config dict (as consumed by
         * {@code openjiuwen.harness.security.engine.PermissionEngine}).
         */
        private Map<String, Object> permissionsConfig = new LinkedHashMap<>();

        public Map<String, Object> getPermissionsConfig() {
            return permissionsConfig;
        }

        public void setPermissionsConfig(Map<String, Object> permissionsConfig) {
            this.permissionsConfig = permissionsConfig;
        }

        @Override
        @SuppressWarnings("unchecked")
        protected TeamPermissionInput read(Map<String, Object> params, Object ctx) {
            Object cfg = params.get("permissions_config");
            if (cfg instanceof Map<?, ?> m) {
                Map<String, Object> typed = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    typed.put(String.valueOf(e.getKey()), e.getValue());
                }
                this.permissionsConfig = typed;
            } else {
                this.permissionsConfig = new LinkedHashMap<>();
            }
            return this;
        }
    }

    // ==================================================================
    // Provider factory functions
    // ==================================================================

    /**
     * Build the skill retrieval prompt rail when the feature is enabled.
     *
     * <p>Risk 9: {@code SkillRetrievalPromptRail} (from
     * {@code jiuwenswarm.agents.harness.common.rails.skill_retrieval_prompt_rail})
     * and {@code SkillManager} (from {@code jiuwenswarm.server.runtime.skill}) are
     * not translated to Java yet. {@link SkillRetrievalToolkit#isSkillRetrievalEnabled()}
     * itself is a stub that returns {@code false}, so this builder short-circuits
     * before touching the missing rail. Replace the rail construction once the
     * prompt rail and the real {@code SkillManager} are ported.
     *
     * @param params  provider params (unused; kept for the provider contract)
     * @param ctx     the per-member build context
     * @return a {@code SkillRetrievalPromptRail}, or {@code null} when the feature
     *         is disabled or the rail is not yet translated
     */
    public static Object buildSkillRetrievalPromptRail(
            Map<String, Object> params, Object ctx) {
        if (!SkillRetrievalToolkit.isSkillRetrievalEnabled()) {
            return null;
        }
        new SkillRetrievalPromptInput().resolve(params, ctx);
        // TODO Risk 9: SkillRetrievalPromptRail + SkillManager not yet translated
        // to agent-core-java. The Python original constructs:
        //   manager = SkillManager()
        //   return SkillRetrievalPromptRail(
        //       manager=manager,
        //       visible_skill_names=lambda: visible_skill_names_for_list_skill(ctx))
        log.warn("[swarm.{}] SkillRetrievalPromptRail not yet translated to Java "
                + "(risk 9); skipped", SKILL_RETRIEVAL_PROMPT);
        return null;
    }

    /**
     * Build the Symphony orchestration prompt rail for the team leader.
     *
     * @param params  provider params (unused; kept for the provider contract)
     * @param ctx     the per-member build context
     * @return a {@link SymphonyOrchestrationRail} for the leader, or {@code null}
     *         for non-leader members
     */
    public static SymphonyOrchestrationRail buildSymphonyOrchestrationRail(
            Map<String, Object> params, Object ctx) {
        String role = getStringAttr(ctx, "role");
        if (role == null || !role.equals("leader")) {
            return null;
        }
        return new SymphonyOrchestrationRail();
    }

    /**
     * Build the runtime prompt rail for a member.
     *
     * <p>Args:
     * <ul>
     *   <li>params — spec params (unused; kept for the provider contract).</li>
     *   <li>ctx — per-member build context.</li>
     * </ul>
     *
     * @return a {@link RuntimePromptRail} bound to the member's language and channel
     */
    public static RuntimePromptRail buildRuntimePromptRail(
            Map<String, Object> params, Object ctx) {
        RuntimePromptInput inp = (RuntimePromptInput)
                new RuntimePromptInput().resolve(params, ctx);
        RuntimePromptRail rail = new RuntimePromptRail(inp.getLanguage(), inp.getChannel());
        // Team members use their own RuntimePromptRail instance. Bind it to the
        // originating request so runtime state is read from the active session
        // instead of the process-wide ``default`` state file.
        rail.setMode(getStringAttr(ctx, "mode"));
        rail.setSessionId(getStringAttr(ctx, "session_id"));
        // Report the member's real working directory. cwd and workspace are
        // separate layers (see openjiuwen.core.sys_operation.cwd): with a project
        // the member runs in the project dir, without one it runs in its own
        // workspace. Reporting anything else makes the model resolve relative
        // paths against a directory the tools never use.
        String cwd = inp.getProjectDir() != null ? inp.getProjectDir() : inp.getMemberWorkspaceRoot();
        rail.setRuntimePaths(cwd, inp.getProjectDir(), inp.getMemberWorkspaceRoot());
        // Without this the member never renders the trusted_dirs policy section a
        // single agent gets from ``_apply_runtime_config_stages``.
        rail.setTrustedDirs(inp.getTrustedDirs());
        return rail;
    }

    /**
     * Build the team skill storage policy rail when the Skill library is known.
     *
     * <p>No team skills directory is passed any more: a team owns no Skill
     * directory, only a visibility document. Authoring targets the one library,
     * and the visibility file is named so the policy can tell the member it is
     * not a Skill source.
     *
     * @param params  provider params (unused; kept for the provider contract)
     * @param ctx     the per-member build context
     * @return a {@link TeamSkillStoragePolicyRail}, or {@code null} when no Skill
     *         library is available
     */
    public static TeamSkillStoragePolicyRail buildTeamSkillStoragePolicyRail(
            Map<String, Object> params, Object ctx) {
        TeamSkillStoragePolicyInput inp = (TeamSkillStoragePolicyInput)
                new TeamSkillStoragePolicyInput().resolve(params, ctx);
        if (inp.getGlobalSkillsDir() == null) {
            return null;
        }
        return new TeamSkillStoragePolicyRail(
                inp.getGlobalSkillsDir(),
                inp.getTeamWsRoot(),
                inp.getTeamSkillVisibilityPath());
    }

    /**
     * Build the rail that reloads Skill views after a library write.
     *
     * <p>Nothing is copied or linked any more, so no session id or team manager is
     * needed: the rail reloads the {@code SkillUseRail} instances mounted on its
     * own agent, which then re-read the library through the member's visibility
     * metadata. No reload hook is injected — the built-in behaviour is exactly
     * what is wanted here.
     *
     * @param params  provider params (unused; kept for the provider contract)
     * @param ctx     the per-member build context
     * @return a {@link TeamSkillLibraryReloadRail}, or {@code null} when no Skill
     *         library is configured
     */
    public static TeamSkillLibraryReloadRail buildTeamSkillLibraryReloadRail(
            Map<String, Object> params, Object ctx) {
        TeamSkillLibraryReloadInput inp = (TeamSkillLibraryReloadInput)
                new TeamSkillLibraryReloadInput().resolve(params, ctx);
        if (inp.getGlobalSkillsDir() == null) {
            return null;
        }
        return new TeamSkillLibraryReloadRail(Path.of(inp.getGlobalSkillsDir()));
    }

    /**
     * Build the team workspace report-path rail when a shared root exists.
     *
     * @param params  provider params (unused; kept for the provider contract)
     * @param ctx     the per-member build context
     * @return a {@link TeamWorkspaceReportPathRail} rooted at the team workspace,
     *         or {@code null} when no shared workspace root is configured
     */
    public static TeamWorkspaceReportPathRail buildTeamWorkspaceReportPathRail(
            Map<String, Object> params, Object ctx) {
        TeamWorkspaceReportPathInput inp = (TeamWorkspaceReportPathInput)
                new TeamWorkspaceReportPathInput().resolve(params, ctx);
        if (inp.getTeamWsRoot() == null) {
            return null;
        }
        TeamWorkspaceReportPathRail rail = new TeamWorkspaceReportPathRail(
                inp.getTeamWsRoot(),
                inp.getProjectDir(),
                inp.getTeamId(),
                inp.getLanguage());
        rail.bindSwarmContext(ctx);
        return rail;
    }

    /**
     * Build the context-compression rail when the context engine is enabled.
     *
     * @param params  provider params (unused; kept for the provider contract)
     * @param ctx     the per-member build context
     * @return a preset {@link ContextProcessorRail} when enabled, otherwise {@code null}
     */
    public static ContextProcessorRail buildContextProcessor(
            Map<String, Object> params, Object ctx) {
        ContextProcessorInput inp = (ContextProcessorInput)
                new ContextProcessorInput().resolve(params, ctx);
        if (!inp.isContextEngineEnabled()) {
            return null;
        }
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("context_engine_config", inp.getContextEngineConfig());
        return TeamRuntimeInheritance.buildContextProcessorRail(cfg);
    }

    /**
     * Build openjiuwen {@code ModelAnomalyDetectionRail} from execution_guard config.
     *
     * <p>Risk 9: {@code com.openjiuwen.harness.rails.ModelAnomalyDetectionRail} is
     * not available in agent-core-java yet. The config gate and the parametric
     * defaults from the Python original are preserved so that, once the rail is
     * ported, only the construction block needs replacing.
     *
     * @param params  provider params (carries {@code rail_config})
     * @param ctx     the per-member build context (unused)
     * @return the anomaly-detection rail, or {@code null} when disabled or unavailable
     */
    public static Object buildModelAnomalyDetection(
            Map<String, Object> params, Object ctx) {
        ModelAnomalyDetectionInput inp = (ModelAnomalyDetectionInput)
                new ModelAnomalyDetectionInput().resolve(params, ctx);
        Map<String, Object> railCfg = inp.getRailConfig() != null
                ? inp.getRailConfig() : new LinkedHashMap<>();
        if (!Boolean.TRUE.equals(railCfg.get("enabled"))) {
            return null;
        }
        // TODO Risk 9: ModelAnomalyDetectionRail not yet translated to
        // agent-core-java. The Python original constructs:
        //   return ModelAnomalyDetectionRail(
        //       max_retries=rail_cfg.get("max_retries", 2),
        //       repeat_min_pattern_chars=rail_cfg.get("repeat_min_pattern_chars", 2),
        //       repeat_max_pattern_chars=rail_cfg.get("repeat_max_pattern_chars", 64),
        //       repeat_min_count=rail_cfg.get("repeat_min_count", 6),
        //       repeat_min_total_chars=rail_cfg.get("repeat_min_total_chars", 160),
        //       repeat_window_chars=rail_cfg.get("repeat_window_chars", 1024),
        //       single_char_repeat_count=rail_cfg.get("single_char_repeat_count", 100),
        //       tool_loop_compact=rail_cfg.get("tool_loop_compact"))
        log.warn("[swarm.{}] ModelAnomalyDetectionRail not yet translated to Java "
                + "(risk 9); skipped", MODEL_ANOMALY_DETECTION);
        return null;
    }

    /**
     * Build user-registered extension rails for a member.
     *
     * <p>Enumerates every registered rail extension and instantiates a fresh
     * instance per member, skipping any that fail to load.
     *
     * @param params  provider params (unused; kept for the provider contract)
     * @param ctx     the per-member build context (unused)
     * @return a list of extension rail instances (possibly empty)
     */
    public static List<Object> buildPluginRails(Map<String, Object> params, Object ctx) {
        RailManager railManager = RailManager.getInstance();
        List<Object> rails = new ArrayList<>();
        for (String railName : railManager.getRegisteredRailNames()) {
            try {
                Object railInstance = railManager.loadRailInstanceWithoutEnabledCheck(railName);
                if (railInstance != null) {
                    rails.add(railInstance);
                }
            } catch (Exception exc) {
                log.warn("[swarm.{}] load extension rail {} failed: {}",
                        PLUGIN_RAILS, railName, exc.getMessage());
            }
        }
        return rails;
    }

    // ── team.permission_policy — TeamPermissionPolicyRail (leader prompt section) ──

    /**
     * Build the permission policy prompt rail for the leader.
     *
     * <p>The config gate matches Python: skip when
     * {@code permissions_config.enabled} is false. The resulting rail injects a
     * redacted permission summary into each current model request.
     *
     * @param params provider params (carries {@code permissions_config})
     * @param ctx    the per-member build context
     * @return the permission policy rail, or {@code null} when disabled
     */
    public static TeamPermissionPolicyRail buildTeamPermissionPolicyRail(
            Map<String, Object> params, Object ctx) {
        TeamPermissionPolicyInput inp = (TeamPermissionPolicyInput)
                new TeamPermissionPolicyInput().resolve(params, ctx);
        if (!getBool(inp.getPermissionsConfig(), "enabled", false)) {
            return null;
        }
        return new TeamPermissionPolicyRail(inp.getPermissionsConfig(), inp.getLanguage());
    }

    // ── team.permission — TeamPermissionRail (swarm-side thin provider) ──

    /**
     * Build the team permission rail (gated on backend + messager + permissions enabled).
     *
     * <p>Thin swarm provider: reads {@code permissions_config} from {@code RailSpec.params}
     * (baked by config_specs) and runtime handles from {@code BuildContext.extras}
     * (injected by AgentConfigurator). The actual permission logic —
     * {@code openjiuwen.harness.security.engine.PermissionEngine},
     * {@code openjiuwen.agent_teams.rails.team_permission_rail.TeamPermissionRail},
     * {@code openjiuwen.agent_teams.rails.team_permission_rail.TeamApprovalOrchestrator}
     * — lives in openjiuwen.
     *
     * <p>Risk 9: the team-context accessors ({@code get_team_backend},
     * {@code get_messager}, {@code get_permissions_override}) and the
     * permission/host/orchestrator classes ({@code TeamPermissionRail},
     * {@code TeamApprovalOrchestrator}, {@code TeamMessageManager},
     * {@code ToolPermissionHost}, {@code narrow_permissions}) are not translated
     * to Java yet, so this provider is stubbed after the config gate.
     *
     * @param params provider params (carries {@code permissions_config})
     * @param ctx    the per-member build context (carries runtime handles in extras)
     * @return the team permission rail, or {@code null} when gated off or unavailable
     */
    public static Object buildTeamPermissionRail(
            Map<String, Object> params, Object ctx) {
        // Risk 9: get_team_backend / get_messager not yet translated to Java.
        Object backend = getTeamBackend(ctx);
        Object messager = getMessager(ctx);
        if (backend == null || messager == null) {
            return null;
        }
        TeamPermissionInput inp = (TeamPermissionInput)
                new TeamPermissionInput().resolve(params, ctx);
        if (!getBool(inp.getPermissionsConfig(), "enabled", false)) {
            return null;
        }
        // TODO Risk 9: TeamPermissionRail, TeamApprovalOrchestrator,
        // TeamMessageManager, ToolPermissionHost and narrow_permissions are not
        // yet translated to agent-core-java. The Python original narrows the
        // permissions config with the per-request override, builds a
        // TeamMessageManager + TeamApprovalOrchestrator + ToolPermissionHost and
        // returns TeamPermissionRail(config=narrowed_config, host=host).
        log.warn("[swarm.{}] TeamPermissionRail + team-context accessors not yet "
                + "translated to Java (risk 9); skipped", TEAM_PERMISSION);
        return null;
    }

    // ==================================================================
    // team_context accessors (Risk 9 stubs)
    //
    // These read runtime handles the openjiuwen team_context module exposes
    // (TeamBackend / Messager / permissions-override dict). That module is not
    // translated to Java yet, so the accessors return null and log a warning,
    // which makes buildTeamPermissionRail short-circuit. Replace once the
    // team_context helpers are ported.
    // ==================================================================

    /**
     * Resolve the team backend handle from the build context.
     *
     * <p>Risk 9: {@code get_team_backend} from
     * {@code openjiuwen.agent_teams.rails.team_context} is not translated yet.
     *
     * @param ctx the build context
     * @return the team backend, or {@code null} (always {@code null} for now)
     */
    private static Object getTeamBackend(Object ctx) {
        // TODO Risk 9: get_team_backend not yet translated to agent-core-java.
        log.warn("[swarm.{}] get_team_backend not yet translated to Java (risk 9)",
                TEAM_PERMISSION);
        return null;
    }

    /**
     * Resolve the messager handle from the build context.
     *
     * <p>Risk 9: {@code get_messager} from
     * {@code openjiuwen.agent_teams.rails.team_context} is not translated yet.
     *
     * @param ctx the build context
     * @return the messager, or {@code null} (always {@code null} for now)
     */
    private static Object getMessager(Object ctx) {
        // TODO Risk 9: get_messager not yet translated to agent-core-java.
        log.warn("[swarm.{}] get_messager not yet translated to Java (risk 9)",
                TEAM_PERMISSION);
        return null;
    }

    // ==================================================================
    // Null-safe reflection / map helpers
    // ==================================================================

    /**
     * Read a {@code String} attribute from an object via reflection, returning
     * {@code null} when the object or attribute is absent. Mirrors the Python
     * {@code getattr(context, attr, None)} semantics the input models rely on.
     *
     * @param obj  the target object (may be null)
     * @param name the attribute name
     * @return the attribute value as a string, or {@code null}
     */
    private static String getStringAttr(Object obj, String name) {
        Object value = getAttribute(obj, name);
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value);
        return s.isEmpty() ? null : s;
    }

    /**
     * Read a {@code List<String>} attribute from an object via reflection,
     * returning {@code null} when absent. Non-string entries are coerced with
     * {@code String.valueOf}.
     *
     * @param obj  the target object (may be null)
     * @param name the attribute name
     * @return the attribute value as a list of strings, or {@code null}
     */
    @SuppressWarnings("unchecked")
    private static List<String> getStringListAttr(Object obj, String name) {
        Object value = getAttribute(obj, name);
        if (value == null) {
            return null;
        }
        if (value instanceof List<?> list) {
            List<String> result = new ArrayList<>();
            for (Object item : list) {
                result.add(item == null ? "" : String.valueOf(item));
            }
            return result;
        }
        return null;
    }

    /**
     * Read a boolean value from a map with a fallback default. Truthy non-boolean
     * values are coerced to {@code true} only when they equal {@code Boolean.TRUE};
     * everything else falls back to the default. This mirrors the Python
     * {@code dict.get(key, default) is True} gate used by the config-gated
     * providers.
     *
     * @param map       the source map (may be null)
     * @param key       the key to read
     * @param fallback  the value returned when the key is absent or not strictly true
     * @return the resolved boolean
     */
    private static boolean getBool(Map<String, Object> map, String key, boolean fallback) {
        if (map == null) {
            return fallback;
        }
        Object value = map.get(key);
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        // Python `is True` is strict; only an explicit truthy boolean enables the gate.
        return fallback;
    }

    /**
     * Reflectively read a field from an object, walking up the class hierarchy.
     * Returns {@code null} when the object is null or the field is absent.
     *
     * @param obj   the target object (may be null)
     * @param name  the field name
     * @return the field value, or {@code null}
     */
    private static Object getAttribute(Object obj, String name) {
        if (obj == null || name == null) {
            return null;
        }
        Class<?> clazz = obj.getClass();
        while (clazz != null) {
            try {
                java.lang.reflect.Field field = clazz.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(obj);
            } catch (NoSuchFieldException ignored) {
                clazz = clazz.getSuperclass();
            } catch (IllegalAccessException e) {
                return null;
            }
        }
        return null;
    }

    // Suppress unused-import-style warnings for locale helper kept for parity.
    @SuppressWarnings("unused")
    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }
}

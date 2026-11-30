/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.swarm.providers;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.harness.rails.skills.TeamSkillCreateRail;
import com.openjiuwen.swarm.agents.harness.ObservabilityRuntime;
import com.openjiuwen.swarm.agents.harness.team.TeamRailRegistry;
import com.openjiuwen.swarm.agents.harness.team.TeamRuntimeInheritance;
import com.openjiuwen.swarm.agents.harness.team.TeamRuntimeInheritance.TeamWorkspaceInfo;
import com.openjiuwen.swarm.agents.harness.team.rails.EvolutionInterruptRail;
import com.openjiuwen.swarm.agents.harness.team.rails.SkillEvolutionRail;
import com.openjiuwen.swarm.agents.harness.team.rails.TeamSkillEvolutionRail;
import com.openjiuwen.swarm.agents.swarm.SwarmBuildContext;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.OpenRouterAttribution;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.ReasoningInjector;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Skill-evolution rail providers for swarm provider-based team assembly.
 *
 * <p>Java translation of
 * {@code jiuwenswarm/agents/swarm/providers/evolution_rails.py}.
 *
 * <p>This module ports the leader-only {@code TeamSkillEvolutionRail} /
 * {@code TeamSkillCreateRail} and the teammate-only {@code SkillEvolutionRail}
 * branches of the legacy {@code team_manager} customizer into config-sourced
 * rail providers.
 *
 * <p>In the legacy flow the customizer built each evolution rail and then
 * imperatively registered it with the process-local {@code TeamRailRegistry}
 * (live-rail bookkeeping, approval/sync targets, hot-reload contexts).
 * Providers, however, only return rail instances and never see the live agent.
 * To preserve that bookkeeping without a customizer, each evolution rail is
 * wrapped in a thin subclass that overrides {@code init(agent)} to perform the
 * same rail registration once openjiuwen attaches the rail to its
 * agent. The build-time context handles are captured on the instance at
 * construction time by the provider factory.
 *
 * <p><b>Risk 9:</b> the real
 * {@code com.openjiuwen.harness.rails.EvolutionInterruptRail},
 * {@code SkillEvolutionRail}, {@code TeamSkillEvolutionRail} and
 * {@code EvolutionReviewRuntime} are not yet available in agent-core-java. The
 * rail types referenced here resolve to stub classes in
 * {@code com.openjiuwen.swarm.agents.harness.team.rails} (and a nested stub
 * below for {@link EvolutionReviewRuntime}) so this provider compiles. Each
 * stub-dependent path logs an SLF4J warning and degrades safely.
 *
 * @since 0.2.5
 */
public final class EvolutionRails {

    private static final Logger log = LoggerFactory.getLogger(EvolutionRails.class);

    private EvolutionRails() {
    }

    // Provider name constants; namespaced under the shared "swarm." prefix.
    public static final String TEAM_SKILL_EVOLUTION = "swarm.team_skill_evolution";
    public static final String TEAM_SKILL_CREATE = "swarm.team_skill_create";
    public static final String MEMBER_SKILL_EVOLUTION = "swarm.member_skill_evolution";
    public static final String EVOLUTION_INTERRUPT = "swarm.evolution_interrupt";

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /**
     * Return the one physical Skill library evolution writes into.
     *
     * <p>Evolution used to be handed a two-root list (team linked view +
     * global source). There is only one root now: authoring, review and reuse
     * all happen in the single library, and who may <i>see</i> a Skill is
     * metadata.
     *
     * @param ctx the per-member build context
     * @return the absolute Skill library path
     */
    private static String skillLibraryDir(SwarmBuildContext ctx) {
        String raw = ctx.getGlobalSkillsDir();
        raw = raw == null ? "" : raw.trim();
        if (!raw.isEmpty()) {
            return raw;
        }
        return String.valueOf(Paths.getAgentSkillsDir());
    }

    /**
     * Build a fully-populated {@link TeamWorkspaceInfo} for rail-context
     * registration.
     *
     * <p>The hot-reload path rebuilds the leader evolution / create rails from
     * the stored {@code TeamRailMountContext.teamWorkspace}; populating every
     * field keeps that rebuild working for provider-mounted teams.
     *
     * @param teamWsRoot              team shared workspace root path
     * @param skillsDir               the single Skill library (rebuild gate +
     *                                authoring root)
     * @param teamId                  team name
     * @param config                  the resolved {@code config.yaml} mapping
     * @param trajectorySpanProcessor process-level trajectory span processor
     * @return a populated {@link TeamWorkspaceInfo}
     */
    private static TeamWorkspaceInfo buildTeamWorkspaceInfo(
            String teamWsRoot,
            String skillsDir,
            String teamId,
            Map<String, Object> config,
            Object trajectorySpanProcessor) {
        TeamWorkspaceInfo info = new TeamWorkspaceInfo();
        info.setRootDir(teamWsRoot);
        info.setSkillsDir(skillsDir);
        info.setTeamId(teamId != null ? teamId : "");
        info.setConfig(config);
        info.setTrajectorySpanProcessor(
                trajectorySpanProcessor != null ? trajectorySpanProcessor
                        : ObservabilityRuntime.getTrajectorySpanProcessor());
        return info;
    }

    /**
     * Register the leader rail-mount context for hot config reloads.
     *
     * <p>Mirrors the legacy customizer's {@code register_team_rail_context}
     * call. Lazy-style: this provider module never imports {@code team_manager}
     * at class load (the swarm assembly entry point is imported from team code
     * paths).
     *
     * @param channel       resolved channel recorded in the rail mount context
     * @param sessionId     active session id owning the rail
     * @param agent         the live member agent the rail was attached to
     * @param teamWorkspace fully-populated {@link TeamWorkspaceInfo} so
     *                      hot-reload can rebuild the leader rails
     */
    private static void registerTeamRailContext(
            String channel,
            String sessionId,
            Object agent,
            TeamWorkspaceInfo teamWorkspace) {
        try {
            TeamRailRegistry railRegistry = TeamRailRegistry.getInstance();
            if (railRegistry.getTeamRailContext(sessionId) != null) {
                return;
            }
            railRegistry.registerTeamRailContext(
                    sessionId,
                    railRegistry.createMountContext(
                            agent,
                            "leader",
                            channel,
                            "cn",
                            null,
                            TeamRuntimeInheritance.getDefaultModelName(null),
                            teamWorkspace.getRootDir(),
                            teamWorkspace.getProjectDir(),
                            teamWorkspace.getSkillsDir(),
                            teamWorkspace.getTeamId(),
                            teamWorkspace.getConfig(),
                            teamWorkspace.getTrajectorySpanProcessor()));
        } catch (Exception exc) {
            log.warn("[EvolutionRails] register_team_rail_context failed: {}", exc.toString());
        }
    }

    /**
     * Build the evolution LLM {@link Model} from the serializable model-config
     * param.
     *
     * <p>Mirrors {@code team_runtime_inheritance.build_evolution_llm} but takes
     * the already resolved (serializable) model config baked into {@code params}
     * at spec-build time, so the live LLM handle is constructed here at build
     * time (never in the schema).
     *
     * @param modelConfig serializable evolution model config
     * @return a two-element array {@code [Model, model_name]}
     */
    @SuppressWarnings("unchecked")
    private static Object[] buildEvolutionLlmFrom(Map<String, Object> modelConfig) {
        if (modelConfig == null) {
            modelConfig = new LinkedHashMap<>();
        }
        Map<String, Object> modelClientConfig = asMapOrEmpty(modelConfig.get("model_client_config"));
        Map<String, Object> modelConfigObj = asMapOrEmpty(modelConfig.get("model_config_obj"));
        Object modelNameRaw = modelConfig.get("model_name");
        String modelName = (modelNameRaw != null && !modelNameRaw.toString().isEmpty())
                ? modelNameRaw.toString() : "gpt-4";

        // inject_attribution_headers (parity with TeamRuntimeInheritance.buildEvolutionLlm)
        try {
            OpenRouterAttribution.injectAttributionHeaders(modelClientConfig);
        } catch (Exception exc) {
            log.debug("[EvolutionRails] inject_attribution_headers failed: {}", exc.toString());
        }

        // Build ModelRequestConfig from reasoning kwargs
        Map<String, Object> requestKwargs = ReasoningInjector.buildReasoningModelRequestKwargs(
                modelClientConfig, modelConfigObj, modelName);
        ModelRequestConfig requestConfig = ModelRequestConfig.builder()
                .modelName(modelName)
                .build();
        for (Map.Entry<String, Object> entry : requestKwargs.entrySet()) {
            requestConfig.setExtraField(entry.getKey(), entry.getValue());
        }

        // Build ModelClientConfig from map (parity with TeamRuntimeInheritance.buildModelClientConfig)
        ModelClientConfig clientConfig = buildModelClientConfig(modelClientConfig);

        return new Object[]{new Model(clientConfig, requestConfig), modelName};
    }

    /**
     * Return the approval interrupt plus evolution rail in registration order.
     *
     * <p>The {@code rail} parameter is typed {@code Object} because the leader
     * evolution rail is a {@link SwarmTeamSkillEvolutionRail} (which extends
     * {@link TeamSkillEvolutionRail}), while the Python signature types it as
     * {@code SkillEvolutionRail}. The rail is only added to the registration
     * list, so the looser type is safe.
     *
     * @param rail          the skill evolution rail
     * @param reviewRuntime the evolution review runtime
     * @param autoSave      evolution auto-save approval flag
     * @param language      member language code
     * @return a list of rails in registration order
     */
    private static List<Object> buildEvolutionApprovalStack(
            Object rail,
            EvolutionReviewRuntime reviewRuntime,
            boolean autoSave,
            String language) {
        List<Object> stack = new ArrayList<>(2);
        EvolutionInterruptRail interrupt = new EvolutionInterruptRail();
        // Risk 9: the real EvolutionInterruptRail constructor takes
        // (review_runtime, submission_service, auto_save, language). The stub has
        // no such constructor; surface the configuration via fields where the
        // stub supports them, and log the un-wired state.
        log.warn("[EvolutionRails] EvolutionInterruptRail is a stub (risk 9): "
                        + "review_runtime={}, auto_save={}, language={} not wired",
                reviewRuntime == null ? "<null>" : "review_runtime",
                autoSave, language);
        stack.add(interrupt);
        stack.add(rail);
        return stack;
    }

    /**
     * Load the set of Skills whose execution is disabled.
     *
     * <p>Risk 9: {@code jiuwenswarm.server.runtime.skill.load_execution_disabled_skills}
     * is not yet available in the Java translation. Returns an empty list so the
     * evolution rails build safely; the disabled-skill gate is a no-op until
     * wired.
     *
     * @return an empty list (stub)
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> loadExecutionDisabledSkills() {
        log.warn("[EvolutionRails] load_execution_disabled_skills not available in Java "
                + "— returning empty list (risk 9)");
        return Collections.emptyList();
    }

    /**
     * Ensure the team evolution watcher is attached for the channel / session.
     *
     * <p>Risk 9: {@code ensure_team_evolution_watcher} is not yet available in
     * the Java translation. Logged and skipped; the watcher is a no-op until
     * wired.
     *
     * @param channel   resolved channel key
     * @param sessionId active session id
     * @param source    the trigger source label
     */
    private static void ensureTeamEvolutionWatcher(String channel, String sessionId, String source) {
        log.warn("[EvolutionRails] ensure_team_evolution_watcher not available in Java "
                        + "— skipped (risk 9): channel={} session={} source={}",
                channel, sessionId, source);
    }

    // ------------------------------------------------------------------
    // Risk 9 stub: EvolutionReviewRuntime
    // ------------------------------------------------------------------

    /**
     * Stub for the evolution review runtime.
     *
     * <p>Risk 9: {@code openjiuwen.harness.rails.evolution.EvolutionReviewRuntime}
     * is not yet available in agent-core-java. This stub exists so the rail
     * builders compile; it must be replaced with the real runtime once
     * translated.
     */
    public static final class EvolutionReviewRuntime {
        /** Construct the stub review runtime. */
        public EvolutionReviewRuntime() {
            log.warn("[EvolutionRails] EvolutionReviewRuntime is a stub (risk 9): "
                    + "review runtime is a no-op until agent-core-java wires it");
        }
    }

    // ------------------------------------------------------------------
    // Rail subclasses
    // ------------------------------------------------------------------

    /**
     * {@code TeamSkillEvolutionRail} that self-registers with the rail registry.
     *
     * <p>On {@code init} it records itself as a live rail, as the session's team
     * skill rail, and registers the workspace-to-global skill sync target,
     * reproducing the leader-side registration the legacy customizer performed.
     */
    public static final class SwarmTeamSkillEvolutionRail extends TeamSkillEvolutionRail {

        private String swarmChannel;
        private String swarmSessionId;
        private String swarmSkillsDir;
        private TeamWorkspaceInfo swarmTeamWorkspace;

        /**
         * Capture the build-time handles needed for rail registration.
         *
         * @param channel                  resolved channel key
         * @param sessionId                active session id owning the rail
         * @param teamWsRoot              team shared workspace root path
         * @param skillsDir               the single Skill library
         * @param teamId                   team name
         * @param config                   the resolved {@code config.yaml} mapping
         * @param trajectorySpanProcessor process-level trajectory span processor
         */
        public void bindSwarmContext(
                String channel,
                String sessionId,
                String teamWsRoot,
                String skillsDir,
                String teamId,
                Map<String, Object> config,
                Object trajectorySpanProcessor) {
            this.swarmChannel = channel;
            this.swarmSessionId = sessionId;
            this.swarmSkillsDir = skillsDir;
            this.swarmTeamWorkspace = buildTeamWorkspaceInfo(
                    teamWsRoot, skillsDir, teamId, config, trajectorySpanProcessor);
        }

        @Override
        public void init(Object agent) {
            super.init(agent);
            try {
                TeamRailRegistry railRegistry = TeamRailRegistry.getInstance();
                railRegistry.registerTeamLiveRail(swarmSessionId, agent, this);
                railRegistry.registerTeamSkillRail(swarmSessionId, this);
                if (railRegistry.consumeTeamEvolutionWatcherDeferred(swarmSessionId)) {
                    ensureTeamEvolutionWatcher(swarmChannel, swarmSessionId, "rail_registered");
                }
                registerTeamRailContext(swarmChannel, swarmSessionId, agent, swarmTeamWorkspace);
                log.info("[swarm.team_skill_evolution] registered live rail "
                                + "(session={}, skills_dir={})",
                        swarmSessionId, swarmSkillsDir);
            } catch (Exception exc) {
                log.warn("[swarm.team_skill_evolution] rail registration failed: {}",
                        exc.toString());
            }
        }
    }

    /**
     * {@code TeamSkillCreateRail} that self-registers with the rail registry.
     */
    public static final class SwarmTeamSkillCreateRail extends TeamSkillCreateRail {

        private String swarmChannel;
        private String swarmSessionId;
        private TeamWorkspaceInfo swarmTeamWorkspace;

        /**
         * Construct the swarm team skill create rail.
         *
         * @param skillsDir               the single Skill library
         * @param language                member language code
         * @param trajectorySpanProcessor process-level trajectory span processor
         */
        public SwarmTeamSkillCreateRail(String skillsDir, String language, Object trajectorySpanProcessor) {
            super(java.nio.file.Paths.get(skillsDir), language, true, 2);
            // Risk 9: trajectory_span_processor is captured on the base rail in
            // Python; the Java TeamSkillCreateRail stub has no such field. Log
            // the un-wired state so it is visible until the real rail lands.
            log.warn("[swarm.team_skill_create] TeamSkillCreateRail trajectory_span_processor "
                            + "not wired (risk 9): processor={}",
                    trajectorySpanProcessor == null ? "<null>" : "set");
        }

        /**
         * Capture the build-time handles needed for rail registration.
         *
         * @param channel                  resolved channel key
         * @param sessionId                active session id owning the rail
         * @param teamWsRoot              team shared workspace root path
         * @param skillsDir               the single Skill library
         * @param teamId                   team name
         * @param config                   the resolved {@code config.yaml} mapping
         * @param trajectorySpanProcessor process-level trajectory span processor
         */
        public void bindSwarmContext(
                String channel,
                String sessionId,
                String teamWsRoot,
                String skillsDir,
                String teamId,
                Map<String, Object> config,
                Object trajectorySpanProcessor) {
            this.swarmChannel = channel;
            this.swarmSessionId = sessionId;
            this.swarmTeamWorkspace = buildTeamWorkspaceInfo(
                    teamWsRoot, skillsDir, teamId, config, trajectorySpanProcessor);
        }

        @Override
        public void init(Object agent) {
            super.init(agent);
            try {
                TeamRailRegistry railRegistry = TeamRailRegistry.getInstance();
                railRegistry.registerTeamLiveRail(swarmSessionId, agent, this);
                railRegistry.registerTeamSkillCreateRail(swarmSessionId, this);
                registerTeamRailContext(swarmChannel, swarmSessionId, agent, swarmTeamWorkspace);
                log.info("[swarm.team_skill_create] registered live rail (session={})",
                        swarmSessionId);
            } catch (Exception exc) {
                log.warn("[swarm.team_skill_create] rail registration failed: {}",
                        exc.toString());
            }
        }
    }

    /**
     * {@code SkillEvolutionRail} that self-registers as a teammate evolution
     * rail.
     *
     * <p>The teammate evolution rail has no approval interrupt, but it is
     * tracked as a live rail so a disabled hot-reload can unregister it from
     * the mounted teammate agent as well as clear the manager registry.
     */
    public static final class SwarmMemberSkillEvolutionRail extends SkillEvolutionRail {

        private String swarmChannel;
        private String swarmSessionId;
        private TeamWorkspaceInfo swarmTeamWorkspace;
        /** Two-element carrier {@code [teamId, language]}. */
        private MemberInfo swarmMemberInfo;

        /**
         * Capture the build-time handles needed for rail registration.
         *
         * @param channel                  resolved channel key
         * @param sessionId                active session id owning the rail
         * @param teamWsRoot              team shared workspace root path
         * @param skillsDir               the single Skill library
         * @param teamId                   team name
         * @param config                   the resolved {@code config.yaml} mapping
         * @param language                 resolved member language code
         * @param trajectorySpanProcessor process-level trajectory span processor
         */
        public void bindSwarmContext(
                String channel,
                String sessionId,
                String teamWsRoot,
                String skillsDir,
                String teamId,
                Map<String, Object> config,
                String language,
                Object trajectorySpanProcessor) {
            this.swarmChannel = channel;
            this.swarmSessionId = sessionId;
            this.swarmTeamWorkspace = buildTeamWorkspaceInfo(
                    teamWsRoot, skillsDir, teamId, config, trajectorySpanProcessor);
            this.swarmMemberInfo = new MemberInfo(
                    teamId != null ? teamId : "", language != null ? language : "cn");
        }

        @Override
        public void init(Object agent) {
            super.init(agent);
            try {
                TeamRailRegistry railRegistry = TeamRailRegistry.getInstance();
                railRegistry.registerTeamLiveRail(swarmSessionId, agent, this);
                railRegistry.registerTeamMemberSkillEvolutionRail(swarmSessionId, this);
                TeamRailMountContextAdapter.registerMemberContext(
                        railRegistry, swarmSessionId, agent, swarmChannel,
                        swarmTeamWorkspace, swarmMemberInfo);
                log.info("[swarm.member_skill_evolution] registered member evolution rail "
                                + "(session={})", swarmSessionId);
            } catch (Exception exc) {
                log.warn("[swarm.member_skill_evolution] rail registration failed: {}",
                        exc.toString());
            }
        }
    }

    // ------------------------------------------------------------------
    // Construction inputs (Python ConstructionInput → plain POJO + resolve)
    // ------------------------------------------------------------------

    /**
     * Construction inputs for the leader team skill-evolution rail.
     *
     * <p>Translation of the Python {@code ConstructionInput} dataclass. Field
     * resolution mirrors {@code param_field} (from {@code params}) and
     * {@code context_field} (from the build context) with their documented
     * defaults.
     */
    public static final class TeamSkillEvolutionInput {
        /** Serializable evolution model config (LLM built at build time). */
        private Map<String, Object> evolutionModelConfig = new LinkedHashMap<>();
        /** Evolution auto-save approval flag. */
        private boolean autoSave = false;
        /** The single Skill library. */
        private String globalSkillsDir;
        /** Member language code. */
        private String language = "cn";
        /** Team role value. */
        private String role;
        /** Team name. */
        private String teamId = "";
        /** Process-level Team trajectory span processor. */
        private Object trajectorySpanProcessor;
        /** Resolved channel key. */
        private String channel = "default";
        /** Active session id. */
        private String sessionId;
        /** Team shared workspace root. */
        private String teamWsRoot;

        public Map<String, Object> getEvolutionModelConfig() { return evolutionModelConfig; }
        public boolean isAutoSave() { return autoSave; }
        public String getGlobalSkillsDir() { return globalSkillsDir; }
        public String getLanguage() { return language; }
        public String getRole() { return role; }
        public String getTeamId() { return teamId; }
        public Object getTrajectorySpanProcessor() { return trajectorySpanProcessor; }
        public String getChannel() { return channel; }
        public String getSessionId() { return sessionId; }
        public String getTeamWsRoot() { return teamWsRoot; }

        /**
         * Resolve the input fields from provider params and the build context.
         *
         * @param params provider params
         * @param ctx    the per-member build context
         * @return the resolved input
         */
        @SuppressWarnings("unchecked")
        public static TeamSkillEvolutionInput resolve(Map<String, Object> params, SwarmBuildContext ctx) {
            TeamSkillEvolutionInput inp = new TeamSkillEvolutionInput();
            if (params == null) {
                params = new LinkedHashMap<>();
            }
            Object emc = params.get("evolution_model_config");
            if (emc instanceof Map<?, ?> m) {
                inp.evolutionModelConfig = new LinkedHashMap<>((Map<String, Object>) (Map<String, ?>) m);
            }
            Object as = params.get("auto_save");
            if (as instanceof Boolean b) {
                inp.autoSave = b;
            }
            inp.globalSkillsDir = ctx.getGlobalSkillsDir();
            inp.language = strOr(ctx.getLanguage(), "cn");
            inp.role = ctx.getRole();
            inp.teamId = strOr(ctx.getTeamId(), "");
            inp.trajectorySpanProcessor = ctx.getTrajectorySpanProcessor();
            inp.channel = strOr(ctx.getChannel(), "default");
            inp.sessionId = ctx.getSessionId();
            inp.teamWsRoot = ctx.getTeamWsRoot();
            return inp;
        }
    }

    /**
     * Construction inputs for the leader team skill-create rail.
     */
    public static final class TeamSkillCreateInput {
        /** The single Skill library. */
        private String globalSkillsDir;
        /** Team skills-visibility.json path (authoring audience). */
        private String teamSkillVisibilityPath;
        /** Member language code. */
        private String language = "cn";
        /** Resolved channel key. */
        private String channel = "default";
        /** Active session id. */
        private String sessionId;
        /** Team shared workspace root. */
        private String teamWsRoot;
        /** Team name. */
        private String teamId = "";
        /** Process-level Team trajectory span processor. */
        private Object trajectorySpanProcessor;

        public String getGlobalSkillsDir() { return globalSkillsDir; }
        public String getTeamSkillVisibilityPath() { return teamSkillVisibilityPath; }
        public String getLanguage() { return language; }
        public String getChannel() { return channel; }
        public String getSessionId() { return sessionId; }
        public String getTeamWsRoot() { return teamWsRoot; }
        public String getTeamId() { return teamId; }
        public Object getTrajectorySpanProcessor() { return trajectorySpanProcessor; }

        /**
         * Resolve the input fields from provider params and the build context.
         *
         * @param params provider params (unused; kept for the provider contract)
         * @param ctx    the per-member build context
         * @return the resolved input
         */
        public static TeamSkillCreateInput resolve(Map<String, Object> params, SwarmBuildContext ctx) {
            TeamSkillCreateInput inp = new TeamSkillCreateInput();
            inp.globalSkillsDir = ctx.getGlobalSkillsDir();
            inp.teamSkillVisibilityPath = ctx.getTeamSkillVisibilityPath();
            inp.language = strOr(ctx.getLanguage(), "cn");
            inp.channel = strOr(ctx.getChannel(), "default");
            inp.sessionId = ctx.getSessionId();
            inp.teamWsRoot = ctx.getTeamWsRoot();
            inp.teamId = strOr(ctx.getTeamId(), "");
            inp.trajectorySpanProcessor = ctx.getTrajectorySpanProcessor();
            return inp;
        }
    }

    /**
     * Construction inputs for the teammate member skill-evolution rail.
     */
    public static final class MemberSkillEvolutionInput {
        /** Serializable evolution model config (LLM built at build time). */
        private Map<String, Object> evolutionModelConfig = new LinkedHashMap<>();
        /** The single Skill library. */
        private String globalSkillsDir;
        /** Member language code. */
        private String language = "cn";
        /** Process-level Team trajectory span processor. */
        private Object trajectorySpanProcessor;
        /** Team name. */
        private String teamId = "";
        /** Resolved channel key. */
        private String channel = "default";
        /** Active session id. */
        private String sessionId;

        public Map<String, Object> getEvolutionModelConfig() { return evolutionModelConfig; }
        public String getGlobalSkillsDir() { return globalSkillsDir; }
        public String getLanguage() { return language; }
        public Object getTrajectorySpanProcessor() { return trajectorySpanProcessor; }
        public String getTeamId() { return teamId; }
        public String getChannel() { return channel; }
        public String getSessionId() { return sessionId; }

        /**
         * Resolve the input fields from provider params and the build context.
         *
         * @param params provider params
         * @param ctx    the per-member build context
         * @return the resolved input
         */
        @SuppressWarnings("unchecked")
        public static MemberSkillEvolutionInput resolve(Map<String, Object> params, SwarmBuildContext ctx) {
            MemberSkillEvolutionInput inp = new MemberSkillEvolutionInput();
            if (params == null) {
                params = new LinkedHashMap<>();
            }
            Object emc = params.get("evolution_model_config");
            if (emc instanceof Map<?, ?> m) {
                inp.evolutionModelConfig = new LinkedHashMap<>((Map<String, Object>) (Map<String, ?>) m);
            }
            inp.globalSkillsDir = ctx.getGlobalSkillsDir();
            inp.language = strOr(ctx.getLanguage(), "cn");
            inp.trajectorySpanProcessor = ctx.getTrajectorySpanProcessor();
            inp.teamId = strOr(ctx.getTeamId(), "");
            inp.channel = strOr(ctx.getChannel(), "default");
            inp.sessionId = ctx.getSessionId();
            return inp;
        }
    }

    // ------------------------------------------------------------------
    // Provider builders (Python @harness_element functions → static methods)
    // ------------------------------------------------------------------

    /**
     * Build the leader-only team skill evolution rail from the config source.
     *
     * <p>Mirrors the leader branch of the legacy {@code build_member_rails}:
     * builds the evolution LLM, applies canonical auto-save behavior, and wires
     * rail registration via the rail subclass {@code init}.
     *
     * @param params provider params (unused; kept for the provider contract)
     * @param ctx    the per-member build context
     * @return {@code [EvolutionInterruptRail, SwarmTeamSkillEvolutionRail]} for
     *         the leader, or an empty list when the member is not the leader or
     *         no Skill library is configured
     */
    public static List<Object> buildTeamSkillEvolutionRail(Map<String, Object> params, SwarmBuildContext ctx) {
        // Cheap gate before resolving (avoids building the evolution LLM for non-leaders).
        if (!Config.getSkillEvolutionEnabled(ctx.getConfig())
                || !"leader".equals(ctx.getRole())
                || ctx.getGlobalSkillsDir() == null || ctx.getGlobalSkillsDir().isEmpty()) {
            return new ArrayList<>();
        }

        try {
            TeamSkillEvolutionInput inp = TeamSkillEvolutionInput.resolve(params, ctx);
            String skillsDir = skillLibraryDir(ctx);
            // Materializing the library itself is one of the two remaining copy /
            // create exceptions: evolution must have somewhere to put a Skill.
            try {
                Files.createDirectories(Path.of(skillsDir));
            } catch (Exception exc) {
                log.warn("[swarm.team_skill_evolution] skills_dir mkdir failed: {}",
                        exc.toString());
            }

            Object[] llmAndName = buildEvolutionLlmFrom(inp.getEvolutionModelConfig());
            Model llmModel = (Model) llmAndName[0];
            String actualModelName = (String) llmAndName[1];

            EvolutionReviewRuntime reviewRuntime = new EvolutionReviewRuntime();
            SwarmTeamSkillEvolutionRail rail = new SwarmTeamSkillEvolutionRail();
            // Risk 9: the real TeamSkillEvolutionRail constructor takes
            // (skills_dir, llm, model, review_runtime, language, signal_trigger,
            // review_trigger, member_role, auto_save, team_id, disabled_skills,
            // trajectory_span_processor). The Java stub has no such constructor;
            // surface what the stub supports and log the un-wired state.
            rail.signalTrigger = false;
            rail.reviewTrigger = true;
            rail.autoSave = inp.isAutoSave();
            log.warn("[swarm.team_skill_evolution] TeamSkillEvolutionRail is a stub (risk 9): "
                            + "llm={}, model={}, language={}, member_role={}, team_id={}, "
                            + "disabled_skills={}, trajectory_span_processor={} not wired",
                    llmModel == null ? "<null>" : "model", actualModelName, inp.getLanguage(),
                    inp.getRole(), inp.getTeamId(), loadExecutionDisabledSkills().size(),
                    inp.getTrajectorySpanProcessor() == null ? "<null>" : "set");

            rail.bindSwarmContext(
                    inp.getChannel(),
                    inp.getSessionId(),
                    inp.getTeamWsRoot(),
                    skillsDir,
                    inp.getTeamId(),
                    ctx.getConfig(),
                    inp.getTrajectorySpanProcessor());
            log.info("[swarm.team_skill_evolution] built: skills_dir={}, model={}, auto_save={}",
                    skillsDir, actualModelName, inp.isAutoSave());
            return buildEvolutionApprovalStack(
                    rail,
                    reviewRuntime,
                    inp.isAutoSave(),
                    inp.getLanguage());
        } catch (Exception exc) {
            log.warn("[swarm.team_skill_evolution] build failed: {}", exc.toString(), exc);
            return new ArrayList<>();
        }
    }

    /**
     * Build the leader-only team skill creation rail from the config source.
     *
     * <p>Mirrors the leader branch of the legacy {@code build_member_rails}:
     * gated on the canonical {@code react.evolution.skill_evolution} switch and
     * a configured Skill library. Created Skills land directly in that one
     * library: the rail is pointed at the library root instead of at a
     * team-scoped staging view, which no longer exists.
     *
     * @param params provider params (unused; kept for the provider contract)
     * @param ctx    the per-member build context
     * @return a {@link SwarmTeamSkillCreateRail} for the leader, or {@code null}
     *         when the member is not the leader, no Skill library is
     *         configured, or skill creation is disabled
     */
    public static SwarmTeamSkillCreateRail buildTeamSkillCreateRail(Map<String, Object> params, SwarmBuildContext ctx) {
        if (!Config.getSkillEvolutionEnabled(ctx.getConfig())
                || !"leader".equals(ctx.getRole())
                || ctx.getGlobalSkillsDir() == null || ctx.getGlobalSkillsDir().isEmpty()) {
            return null;
        }

        TeamSkillCreateInput inp = TeamSkillCreateInput.resolve(params, ctx);
        String skillsDir = skillLibraryDir(ctx);
        try {
            SwarmTeamSkillCreateRail rail = new SwarmTeamSkillCreateRail(
                    skillsDir,
                    inp.getLanguage(),
                    inp.getTrajectorySpanProcessor() != null
                            ? inp.getTrajectorySpanProcessor()
                            : ObservabilityRuntime.getTrajectorySpanProcessor());
            rail.bindSwarmContext(
                    inp.getChannel(),
                    inp.getSessionId(),
                    inp.getTeamWsRoot(),
                    skillsDir,
                    inp.getTeamId(),
                    ctx.getConfig(),
                    inp.getTrajectorySpanProcessor());
            log.info("[swarm.team_skill_create] built: skills_dir={}, team_visibility={}",
                    skillsDir, inp.getTeamSkillVisibilityPath());
            return rail;
        } catch (Exception exc) {
            log.warn("[swarm.team_skill_create] build failed: {}", exc.toString(), exc);
            return null;
        }
    }

    /**
     * Build the teammate-only member skill evolution rail from the config source.
     *
     * <p>Replicates {@code build_skill_evolution_rail} ({@code auto_save=True}
     * and disabled skills) but constructs the swarm subclass so the rail can
     * self-register with the rail registry from its {@code init}.
     *
     * @param params provider params (unused; kept for the provider contract)
     * @param ctx    the per-member build context
     * @return a singleton list {@code [SwarmMemberSkillEvolutionRail]} for
     *         non-leader members, or an empty list when the member is the leader
     *         or no Skill library is configured
     */
    public static List<Object> buildMemberSkillEvolutionRail(Map<String, Object> params, SwarmBuildContext ctx) {
        // Cheap gate before resolving (avoids building the evolution LLM for the leader).
        if (!Config.getSkillEvolutionEnabled(ctx.getConfig())
                || "leader".equals(ctx.getRole())
                || ctx.getGlobalSkillsDir() == null || ctx.getGlobalSkillsDir().isEmpty()) {
            return new ArrayList<>();
        }

        try {
            MemberSkillEvolutionInput inp = MemberSkillEvolutionInput.resolve(params, ctx);
            String skillsDir = skillLibraryDir(ctx);
            Object[] llmAndName = buildEvolutionLlmFrom(inp.getEvolutionModelConfig());
            Model llmModel = (Model) llmAndName[0];
            String actualModelName = (String) llmAndName[1];

            EvolutionReviewRuntime reviewRuntime = new EvolutionReviewRuntime();
            SwarmMemberSkillEvolutionRail rail = new SwarmMemberSkillEvolutionRail();
            // Risk 9: the real SkillEvolutionRail constructor takes
            // (skills_dir, llm, model, review_runtime, language, signal_trigger,
            // auto_save, review_trigger, disabled_skills,
            // trajectory_span_processor). The Java stub has no such constructor;
            // surface what the stub supports and log the un-wired state.
            rail.signalTrigger = true;
            rail.reviewTrigger = false;
            rail.autoSave = true;
            log.warn("[swarm.member_skill_evolution] SkillEvolutionRail is a stub (risk 9): "
                            + "llm={}, model={}, language={}, disabled_skills={}, "
                            + "trajectory_span_processor={} not wired",
                    llmModel == null ? "<null>" : "model", actualModelName, inp.getLanguage(),
                    loadExecutionDisabledSkills().size(),
                    inp.getTrajectorySpanProcessor() == null ? "<null>" : "set");

            rail.bindSwarmContext(
                    inp.getChannel(),
                    inp.getSessionId(),
                    ctx.getTeamWsRoot(),
                    skillsDir,
                    inp.getTeamId(),
                    ctx.getConfig(),
                    inp.getLanguage(),
                    inp.getTrajectorySpanProcessor());
            log.info("[swarm.member_skill_evolution] built: model={}, auto_save={}, "
                            + "trajectory_span_processor={}",
                    actualModelName, true, inp.getTrajectorySpanProcessor() != null);
            List<Object> rails = new ArrayList<>(1);
            rails.add(rail);
            return rails;
        } catch (Exception exc) {
            log.warn("[swarm.member_skill_evolution] build failed: {}", exc.toString(), exc);
            return new ArrayList<>();
        }
    }

    // ------------------------------------------------------------------
    // Small carrier / adapter types
    // ------------------------------------------------------------------

    /** Carrier for the {@code (team_id, language)} tuple from the Python code. */
    private static final class MemberInfo {
        final String teamId;
        final String language;

        MemberInfo(String teamId, String language) {
            this.teamId = teamId;
            this.language = language;
        }
    }

    /**
     * Adapter for the optional {@code register_team_member_rail_context} call.
     *
     * <p>Python uses {@code getattr(team_manager, "register_team_member_rail_context", None)}
     * and only calls it when callable. The Java registry exposes the method,
     * so this delegates directly; failures are logged and swallowed so the
     * rail still registers as a live rail.
     */
    private static final class TeamRailMountContextAdapter {
        private TeamRailMountContextAdapter() {
        }

        static void registerMemberContext(
                TeamRailRegistry railRegistry,
                String sessionId,
                Object agent,
                String channel,
                TeamWorkspaceInfo teamWorkspace,
                MemberInfo memberInfo) {
            try {
                railRegistry.registerTeamMemberRailContext(
                        sessionId,
                        railRegistry.createMountContext(
                                agent,
                                "teammate",
                                channel,
                                memberInfo.language,
                                null,
                                "gpt-4",
                                teamWorkspace.getRootDir(),
                                teamWorkspace.getProjectDir(),
                                teamWorkspace.getSkillsDir(),
                                memberInfo.teamId,
                                teamWorkspace.getConfig(),
                                teamWorkspace.getTrajectorySpanProcessor()));
            } catch (Exception exc) {
                log.warn("[swarm.member_skill_evolution] register_team_member_rail_context failed: {}",
                        exc.toString());
            }
        }
    }

    // ------------------------------------------------------------------
    // Private map helpers (parity with TeamRuntimeInheritance)
    // ------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMapOrEmpty(Object obj) {
        if (obj instanceof Map<?, ?> m) {
            return new LinkedHashMap<>((Map<String, Object>) (Map<String, ?>) m);
        }
        return new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static ModelClientConfig buildModelClientConfig(Map<String, Object> mcc) {
        ModelClientConfig.Builder builder = ModelClientConfig.builder();
        if (mcc == null) {
            mcc = new LinkedHashMap<>();
        }
        for (Map.Entry<String, Object> entry : mcc.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            boolean set = false;
            for (java.lang.reflect.Method method : builder.getClass().getMethods()) {
                if (method.getName().equals(key) && method.getParameterCount() == 1) {
                    Class<?> paramType = method.getParameterTypes()[0];
                    try {
                        if (paramType == String.class) {
                            method.invoke(builder, value != null ? value.toString() : null);
                        } else if (paramType == double.class || paramType == Double.class) {
                            method.invoke(builder, value != null ? ((Number) value).doubleValue() : 0.0);
                        } else if (paramType == int.class || paramType == Integer.class) {
                            method.invoke(builder, value != null ? ((Number) value).intValue() : 0);
                        } else if (paramType == boolean.class || paramType == Boolean.class) {
                            method.invoke(builder, Boolean.TRUE.equals(value));
                        } else {
                            method.invoke(builder, value);
                        }
                        set = true;
                    } catch (IllegalAccessException | java.lang.reflect.InvocationTargetException ignored) {
                        // try next method with the same name
                    }
                    if (set) {
                        break;
                    }
                }
            }
            if (!set) {
                builder.extraFields(java.util.Map.of(key, value));
            }
        }
        try {
            return builder.build();
        } catch (Exception e) {
            log.warn("[EvolutionRails] Failed to build ModelClientConfig: {}", e.getMessage());
            return ModelClientConfig.builder().build();
        }
    }

    private static String strOr(String value, String fallback) {
        if (value == null || value.isEmpty()) {
            return fallback;
        }
        return value;
    }
}

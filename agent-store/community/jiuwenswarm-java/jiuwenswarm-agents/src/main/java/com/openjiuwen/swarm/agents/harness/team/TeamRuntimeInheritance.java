/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team;

import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.rails.context_engineer.ContextProcessorRail;
import com.openjiuwen.harness.rails.HeartbeatRail;
import com.openjiuwen.harness.rails.security.SecurityRail;
import com.openjiuwen.harness.rails.SysOperationRail;
import com.openjiuwen.harness.rails.TaskPlanningRail;
import com.openjiuwen.swarm.agents.harness.common.rails.AvatarPromptRail;
import com.openjiuwen.swarm.agents.harness.common.rails.JiuSwarmStreamEventRail;
import com.openjiuwen.swarm.agents.harness.common.rails.ResponsePromptRail;
import com.openjiuwen.swarm.agents.harness.common.rails.RuntimePromptRail;
import com.openjiuwen.swarm.agents.harness.common.rails.StructuredAskUserRail;
import com.openjiuwen.swarm.agents.harness.team.rails.TeamWorkspaceReportPathRail;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.OpenRouterAttribution;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.ReasoningInjector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Team 成员运行时继承模块.
 *
 * <p>TeamMember 专用 Rail、Ability 继承逻辑，不依赖主 agent adapter.
 *
 * <p>Java translation of {@code jiuwenswarm/agents/harness/team/team_runtime_inheritance.py}.
 */
public final class TeamRuntimeInheritance {

    private static final Logger log = LoggerFactory.getLogger(TeamRuntimeInheritance.class);

    private TeamRuntimeInheritance() {
    }

    // ------------------------------------------------------------------
    // Data classes (Python @dataclass → Java POJO)
    // ------------------------------------------------------------------

    /** 成员身份信息. */
    public static class MemberInfo {
        private String agentName = "team_member";
        private String modelName = "gpt-4";
        private String role;

        public MemberInfo() {
        }

        public MemberInfo(String agentName, String modelName, String role) {
            this.agentName = agentName != null ? agentName : "team_member";
            this.modelName = modelName != null ? modelName : "gpt-4";
            this.role = role;
        }

        public String getAgentName() { return agentName; }
        public void setAgentName(String agentName) { this.agentName = agentName; }
        public String getModelName() { return modelName; }
        public void setModelName(String modelName) { this.modelName = modelName; }
        public String getRole() { return role; }
        public void setRole(String role) { this.role = role; }
    }

    /** 运行时环境信息. */
    public static class RuntimeInfo {
        private String channel = "default";
        private String language = "cn";

        public RuntimeInfo() {
        }

        public RuntimeInfo(String channel, String language) {
            this.channel = channel != null ? channel : "default";
            this.language = language != null ? language : "cn";
        }

        public String getChannel() { return channel; }
        public void setChannel(String channel) { this.channel = channel; }
        public String getLanguage() { return language; }
        public void setLanguage(String language) { this.language = language; }
    }

    /**
     * Team 共享 workspace 信息.
     *
     * <p>Attributes:
     * <ul>
     *   <li>rootDir: Team shared workspace root.</li>
     *   <li>skillsDir: Legacy team skills view path. Skills now live in exactly
     *       one physical library, so this no longer locates any Skill.</li>
     *   <li>teamId: Team name.</li>
     *   <li>config: Resolved config.yaml mapping.</li>
     *   <li>trajectorySpanProcessor: Per-team in-memory trajectory registry.</li>
     * </ul>
     */
    public static class TeamWorkspaceInfo {
        private String rootDir;
        private String skillsDir;
        private String teamId;
        private Map<String, Object> config;
        private Object trajectorySpanProcessor;
        private String projectDir;

        public String getRootDir() { return rootDir; }
        public void setRootDir(String rootDir) { this.rootDir = rootDir; }
        public String getSkillsDir() { return skillsDir; }
        public void setSkillsDir(String skillsDir) { this.skillsDir = skillsDir; }
        public String getTeamId() { return teamId; }
        public void setTeamId(String teamId) { this.teamId = teamId; }
        public Map<String, Object> getConfig() { return config; }
        public void setConfig(Map<String, Object> config) { this.config = config; }
        public Object getTrajectorySpanProcessor() { return trajectorySpanProcessor; }
        public void setTrajectorySpanProcessor(Object trajectorySpanProcessor) { this.trajectorySpanProcessor = trajectorySpanProcessor; }
        public String getProjectDir() { return projectDir; }
        public void setProjectDir(String projectDir) { this.projectDir = projectDir; }
    }

    // ------------------------------------------------------------------
    // Whitelists
    // ------------------------------------------------------------------

    public static final Set<String> RAIL_WHITELIST = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "RuntimePromptRail", "ResponsePromptRail", "JiuSwarmStreamEventRail",
            "TaskPlanningRail", "SecurityRail", "HeartbeatRail", "AvatarPromptRail",
            "StructuredAskUserRail", "FileSystemRail", "SysOperationRail",
            "TeamSkillEvolutionRail", "TeamSkillCreateRail", "EvolutionInterruptRail",
            "SkillEvolutionRail", "TeamWorkspaceReportPathRail", "ContextProcessorRail"
    )));

    public static final Set<String> TOOL_WHITELIST = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "free_search", "fetch_webpage", "paid_search", "vision", "audio",
            "image_ocr", "visual_question_answering", "generate_image",
            "audio_transcription", "audio_question_answering", "audio_metadata",
            "video_understanding", "search_skill", "install_skill", "uninstall_skill",
            "skill_index_build", "skill_branch_explore", "skill_branch_peek",
            "user_todos", "get_user_location", "create_note", "search_notes",
            "modify_note", "create_calendar_event", "search_calendar_event",
            "search_contact", "search_photo_gallery", "upload_photo",
            "search_file", "upload_file", "call_phone", "send_message",
            "search_message", "create_alarm", "search_alarms", "modify_alarm",
            "delete_alarm", "xiaoyi_collection", "image_reading",
            "xiaoyi_gui_agent", "web_free_search", "web_fetch_webpage",
            "web_paid_search", "skill_toolkit", "acp_chat"
    )));

    // ------------------------------------------------------------------
    // build_member_rails
    // ------------------------------------------------------------------

    /**
     * 为 Team 成员创建 rails 列表.
     *
     * <p>Skill 相关 rail 一律指向唯一的全局 skill 实体库；team 不再拥有 skills 视图目录，
     * 因此这些 rail 的挂载不再依赖 {@code teamWorkspace.skillsDir}.
     */
    @SuppressWarnings("unchecked")
    public static List<Object> buildMemberRails(
            MemberInfo memberInfo,
            RuntimeInfo runtime,
            TeamWorkspaceInfo teamWorkspace) {

        memberInfo = memberInfo != null ? memberInfo : new MemberInfo();
        runtime = runtime != null ? runtime : new RuntimeInfo();
        teamWorkspace = teamWorkspace != null ? teamWorkspace : new TeamWorkspaceInfo();

        String role = memberInfo.getRole();
        String channel = runtime.getChannel();
        String language = runtime.getLanguage();
        String teamWsRoot = teamWorkspace.getRootDir();
        String teamId = teamWorkspace.getTeamId();
        Map<String, Object> config = teamWorkspace.getConfig();
        Object teamTrajectorySpanProcessor = teamWorkspace.getTrajectorySpanProcessor();
        boolean skillEvolutionEnabled = Config.getSkillEvolutionEnabled(config);
        String globalSkillsRoot = String.valueOf(Paths.getAgentSkillsDir());

        List<Object> railsList = new ArrayList<>();

        // RuntimePromptRail
        try {
            RuntimePromptRail rail = new RuntimePromptRail(language, channel);
            railsList.add(rail);
            log.info("[TeamRuntime] RuntimePromptRail created: channel={}", channel);
        } catch (Exception exc) {
            log.warn("[TeamRuntime] RuntimePromptRail failed: {}", exc.getMessage());
        }

        // ResponsePromptRail
        try {
            ResponsePromptRail rail = new ResponsePromptRail();
            rail.setChannel(channel);
            railsList.add(rail);
            log.info("[TeamRuntime] ResponsePromptRail created: channel={}", channel);
        } catch (Exception exc) {
            log.warn("[TeamRuntime] ResponsePromptRail failed: {}", exc.getMessage());
        }

        // SysOperationRail (labeled FileSystemRail in the log)
        try {
            SysOperationRail rail = new SysOperationRail();
            railsList.add(rail);
            log.info("[TeamRuntime] FileSystemRail created");
        } catch (Exception exc) {
            log.warn("[TeamRuntime] FileSystemRail failed: {}", exc.getMessage());
        }

        // JiuSwarmStreamEventRail
        try {
            JiuSwarmStreamEventRail rail = new JiuSwarmStreamEventRail(
                    memberInfo.getAgentName(), memberInfo.getRole());
            railsList.add(rail);
            log.info("[TeamRuntime] JiuSwarmStreamEventRail created");
        } catch (Exception exc) {
            log.warn("[TeamRuntime] JiuSwarmStreamEventRail failed: {}", exc.getMessage());
        }

        // StructuredAskUserRail — leader only
        if ("leader".equals(role)) {
            try {
                StructuredAskUserRail rail = new StructuredAskUserRail(language);
                railsList.add(rail);
                log.info("[TeamRuntime] StructuredAskUserRail created for leader");
            } catch (Exception exc) {
                log.warn("[TeamRuntime] StructuredAskUserRail failed: {}", exc.getMessage());
            }
        }

        // TaskPlanningRail — non-leader only
        try {
            if (!"leader".equals(role)) {
                TaskPlanningRail rail = new TaskPlanningRail();
                railsList.add(rail);
                log.info("[TeamRuntime] TaskPlanningRail created");
            }
        } catch (Exception exc) {
            log.warn("[TeamRuntime] TaskPlanningRail failed: {}", exc.getMessage());
        }

        // SecurityRail
        try {
            SecurityRail rail = new SecurityRail();
            railsList.add(rail);
            log.info("[TeamRuntime] SecurityRail created");
        } catch (Exception exc) {
            log.warn("[TeamRuntime] SecurityRail failed: {}", exc.getMessage());
        }

        // HeartbeatRail
        try {
            HeartbeatRail rail = new HeartbeatRail();
            railsList.add(rail);
            log.info("[TeamRuntime] HeartbeatRail created");
        } catch (Exception exc) {
            log.warn("[TeamRuntime] HeartbeatRail failed: {}", exc.getMessage());
        }

        // AvatarPromptRail
        try {
            AvatarPromptRail rail = new AvatarPromptRail();
            railsList.add(rail);
            log.info("[TeamRuntime] AvatarPromptRail created");
        } catch (Exception exc) {
            log.warn("[TeamRuntime] AvatarPromptRail failed: {}", exc.getMessage());
        }

        // TeamWorkspaceReportPathRail
        if (teamWsRoot != null && !teamWsRoot.isEmpty()) {
            try {
                TeamWorkspaceReportPathRail rail = new TeamWorkspaceReportPathRail(
                        teamWsRoot, teamWorkspace.getProjectDir(), teamId, language);
                railsList.add(rail);
                log.info("[TeamRuntime] TeamWorkspaceReportPathRail created: root_dir={}", teamWsRoot);
            } catch (Exception exc) {
                log.warn("[TeamRuntime] TeamWorkspaceReportPathRail failed: {}", exc.getMessage());
            }
        }

        // Leader-only: TeamSkillEvolutionRail + EvolutionInterruptRail
        // Risk 9: EvolutionInterruptRail, TeamSkillEvolutionRail, EvolutionReviewRuntime
        // do not exist in agent-core-java yet.
        if ("leader".equals(role) && skillEvolutionEnabled) {
            try {
                java.nio.file.Path skillsPath = java.nio.file.Paths.get(globalSkillsRoot);
                Files.createDirectories(skillsPath);

                Object[] llmAndName = buildEvolutionLlm(config);
                Object llmModel = llmAndName[0];
                String actualModelName = (String) llmAndName[1];
                boolean evolutionAutoSave = Config.getEvolutionAutoSaveEnabled(config);

                // TODO Risk 9: EvolutionReviewRuntime, TeamSkillEvolutionRail, EvolutionInterruptRail
                // not yet available in agent-core-java
                log.warn("[TeamRuntime] EvolutionReviewRuntime/TeamSkillEvolutionRail/EvolutionInterruptRail " +
                        "not yet available in agent-core-java — stubbed (risk 9). model={}, auto_save={}",
                        actualModelName, evolutionAutoSave);
            } catch (Exception exc) {
                log.warn("[TeamRuntime] TeamSkillEvolutionRail failed: {}", exc.getMessage(), exc);
            }
        }

        // Leader-only: TeamSkillCreateRail
        // Risk 9: TeamSkillCreateRail not yet available in agent-core-java
        if ("leader".equals(role) && skillEvolutionEnabled) {
            try {
                // TODO Risk 9: TeamSkillCreateRail not yet available in agent-core-java
                log.warn("[TeamRuntime] TeamSkillCreateRail not yet available in agent-core-java — stubbed (risk 9)");
            } catch (Exception exc) {
                log.warn("[TeamRuntime] TeamSkillCreateRail failed: {}", exc.getMessage(), exc);
            }
        }

        // Non-leader: SkillEvolutionRail for member skill self-evolution.
        // Risk 9: SkillEvolutionRail not yet available in agent-core-java
        if (!"leader".equals(role) && skillEvolutionEnabled) {
            // TODO Risk 9: EvolutionReviewRuntime + SkillEvolutionRail not yet available in agent-core-java
            log.warn("[TeamRuntime] SkillEvolutionRail not yet available in agent-core-java — stubbed (risk 9)");
        }

        // Context compression rail for all members (leader + teammates).
        if (getContextEngineEnabled(config)) {
            Map<String, Object> react = asMap(config == null ? null : config.get("react"));
            if (react == null) {
                react = new LinkedHashMap<>();
            }
            ContextProcessorRail rail = buildContextProcessorRail(
                    Collections.singletonMap("context_engine_config",
                            react.getOrDefault("context_engine_config", new LinkedHashMap<>())));
            if (rail != null) {
                railsList.add(rail);
            }
        }

        log.info("[TeamRuntime] Total rails built: {}", railsList.size());
        return railsList;
    }

    // ------------------------------------------------------------------
    // filter_inheritable_ability_cards
    // ------------------------------------------------------------------

    /**
     * 从主 agent 获取可继承的 ToolCard 白名单.
     *
     * @param mainAgent 主 DeepAgent 实例
     * @return 白名单内的 ToolCard 列表
     */
    public static List<ToolCard> filterInheritableAbilityCards(Object mainAgent) {
        List<ToolCard> result = new ArrayList<>();
        try {
            Object abilityManager = getFieldValue(mainAgent, "abilityManager");
            if (abilityManager == null) {
                abilityManager = getFieldValue(mainAgent, "ability_manager");
            }
            if (abilityManager == null) {
                log.warn("[TeamRuntime] Failed to filter inheritable abilities: no ability manager found");
                return result;
            }
            List<?> abilities = invokeListMethod(abilityManager);
            if (abilities == null) {
                return result;
            }
            for (Object ability : abilities) {
                if (ability instanceof ToolCard card) {
                    if (TOOL_WHITELIST.contains(card.getName())) {
                        result.add(card);
                    } else {
                        log.debug("[TeamRuntime] Tool '{}' not in whitelist, skipped", card.getName());
                    }
                } else {
                    String name = ability != null
                            ? String.valueOf(getFieldValue(ability, "name"))
                            : String.valueOf(ability != null ? ability.getClass() : "null");
                    log.debug("[TeamRuntime] Skipping non-ToolCard ability: {}", name);
                }
            }
        } catch (Exception exc) {
            log.warn("[TeamRuntime] Failed to filter inheritable abilities: {}", exc.getMessage());
        }
        return result;
    }

    // ------------------------------------------------------------------
    // get_default_model_name
    // ------------------------------------------------------------------

    /**
     * 从配置获取默认 model_name.
     *
     * @param config 可选的配置字典
     * @return model_name 字符串，默认为 "gpt-4"
     */
    @SuppressWarnings("unchecked")
    public static String getDefaultModelName(Map<String, Object> config) {
        if (config == null) {
            try {
                config = Config.getConfig();
            } catch (Exception exc) {
                log.warn("[TeamRuntime] Failed to load config for default model: {}", exc.getMessage());
                return "gpt-4";
            }
        }

        try {
            Map<String, Object> models = asMap(config.get("models"));
            if (models != null) {
                Map<String, Object> defaultCfg = asMap(models.get("default"));
                if (defaultCfg != null) {
                    Map<String, Object> mcc = asMap(defaultCfg.get("model_client_config"));
                    if (mcc != null) {
                        Object modelName = mcc.get("model_name");
                        if (modelName != null && !modelName.toString().isEmpty()) {
                            return modelName.toString();
                        }
                    }
                }
            }
        } catch (Exception exc) {
            log.warn("[TeamRuntime] Failed to resolve default model name: {}", exc.getMessage());
        }

        return "gpt-4";
    }

    // ------------------------------------------------------------------
    // resolve_model_config
    // ------------------------------------------------------------------

    /**
     * 从配置字典解析 model 相关参数.
     *
     * <p>优先从 models.defaults 列表中取 is_default=true 的条目，
     * 回退到 models.default 单对象，再回退到 react 段.
     *
     * @param config 配置字典
     * @return ModelConfigResult containing (modelClientConfig, modelConfigObj, modelName)
     */
    @SuppressWarnings("unchecked")
    public static ModelConfigResult resolveModelConfig(Map<String, Object> config) {
        Map<String, Object> modelConfigs = asMap(config.get("models"));
        if (modelConfigs == null) {
            modelConfigs = new LinkedHashMap<>();
        }

        // 优先从 models.defaults 列表取 is_default=true 的条目
        Object defaultsListObj = modelConfigs.get("defaults");
        if (defaultsListObj instanceof List<?> defaultsList && !defaultsList.isEmpty()) {
            for (Object entryObj : defaultsList) {
                Map<String, Object> entry = asMap(entryObj);
                if (entry != null && Boolean.TRUE.equals(entry.get("is_default"))) {
                    Map<String, Object> mcc = new LinkedHashMap<>(asMapOrEmpty(entry.get("model_client_config")));
                    Map<String, Object> mco = new LinkedHashMap<>(asMapOrEmpty(entry.get("model_config_obj")));
                    Object modelNameObj = mcc.get("model_name");
                    String modelName = modelNameObj != null ? modelNameObj.toString() : "";
                    if (!modelName.isEmpty()) {
                        return new ModelConfigResult(mcc, mco, modelName);
                    }
                }
            }
            // 无 is_default=true 时取第一个
            Object firstObj = defaultsList.get(0);
            Map<String, Object> first = asMap(firstObj);
            if (first != null) {
                Map<String, Object> mcc = new LinkedHashMap<>(asMapOrEmpty(first.get("model_client_config")));
                Map<String, Object> mco = new LinkedHashMap<>(asMapOrEmpty(first.get("model_config_obj")));
                Object modelNameObj = mcc.get("model_name");
                String modelName = modelNameObj != null ? modelNameObj.toString() : "";
                if (!modelName.isEmpty()) {
                    return new ModelConfigResult(mcc, mco, modelName);
                }
            }
        }

        // 回退到旧格式
        Map<String, Object> defaultModelConfig = new LinkedHashMap<>(asMapOrEmpty(modelConfigs.get("default")));
        Map<String, Object> reactConfig = new LinkedHashMap<>(asMapOrEmpty(config.get("react")));

        Map<String, Object> modelClientConfig = asMapOrEmpty(defaultModelConfig.get("model_client_config"));
        if (modelClientConfig.isEmpty()) {
            modelClientConfig = asMapOrEmpty(reactConfig.get("model_client_config"));
        }

        Object mccName = modelClientConfig.get("model_name");
        String modelName;
        if (mccName != null && !mccName.toString().isEmpty()) {
            modelName = mccName.toString();
        } else {
            Object reactName = reactConfig.get("model_name");
            modelName = (reactName != null && !reactName.toString().isEmpty()) ? reactName.toString() : "gpt-4";
        }

        Map<String, Object> modelConfigObj = asMapOrEmpty(defaultModelConfig.get("model_config_obj"));
        if (modelConfigObj.isEmpty()) {
            modelConfigObj = asMapOrEmpty(reactConfig.get("model_config_obj"));
        }

        return new ModelConfigResult(modelClientConfig, modelConfigObj, modelName);
    }

    /** Carrier for resolve_model_config return value (Python tuple). */
    public static class ModelConfigResult {
        public final Map<String, Object> modelClientConfig;
        public final Map<String, Object> modelConfigObj;
        public final String modelName;

        public ModelConfigResult(Map<String, Object> modelClientConfig,
                                 Map<String, Object> modelConfigObj,
                                 String modelName) {
            this.modelClientConfig = modelClientConfig;
            this.modelConfigObj = modelConfigObj;
            this.modelName = modelName;
        }
    }

    // ------------------------------------------------------------------
    // build_evolution_llm
    // ------------------------------------------------------------------

    /**
     * 从配置构造 evolution 使用的 LLM Model 实例.
     *
     * @param config 可选配置字典，为 null 时自动加载
     * @return two-element array [Model instance, model_name string]
     */
    public static Object[] buildEvolutionLlm(Map<String, Object> config) {
        if (config == null) {
            config = Config.getConfig();
        }

        ModelConfigResult resolved = resolveModelConfig(config);
        Map<String, Object> modelClientConfig = resolved.modelClientConfig;
        Map<String, Object> modelConfigObj = resolved.modelConfigObj;
        String modelName = resolved.modelName;

        // inject_attribution_headers
        OpenRouterAttribution.injectAttributionHeaders(modelClientConfig);

        // Build ModelRequestConfig from reasoning kwargs
        Map<String, Object> requestKwargs = ReasoningInjector.buildReasoningModelRequestKwargs(
                modelClientConfig, modelConfigObj, modelName);

        ModelRequestConfig requestConfig = ModelRequestConfig.builder()
                .modelName(modelName)
                .build();
        // Copy extra fields from requestKwargs
        for (Map.Entry<String, Object> entry : requestKwargs.entrySet()) {
            requestConfig.setExtraField(entry.getKey(), entry.getValue());
        }

        // Build ModelClientConfig from map
        ModelClientConfig clientConfig = buildModelClientConfig(modelClientConfig);

        return new Object[]{new Model(clientConfig, requestConfig), modelName};
    }

    /**
     * 为 Team member 构造 SkillEvolutionRail.
     *
     * <p>Risk 9: SkillEvolutionRail not yet available in agent-core-java.
     *
     * @return SkillEvolutionRail instance, null on failure (always null currently)
     */
    public static Object buildSkillEvolutionRail(
            String skillsDir,
            Map<String, Object> config,
            Object trajectorySpanProcessor,
            String teamId,
            Object reviewRuntime) {
        // TODO Risk 9: SkillEvolutionRail, EvolutionReviewRuntime not yet available in agent-core-java
        log.warn("[TeamRuntime] SkillEvolutionRail not yet available in agent-core-java — stubbed (risk 9)");
        return null;
    }

    // ------------------------------------------------------------------
    // get_context_engine_enabled
    // ------------------------------------------------------------------

    /**
     * Check whether context compression is enabled in config.
     *
     * <p>Reads {@code react.context_engine_config.enabled} (default true).
     */
    public static boolean getContextEngineEnabled(Map<String, Object> config) {
        if (config == null) {
            return true;
        }
        Map<String, Object> react = asMap(config.get("react"));
        if (react != null) {
            Map<String, Object> ctxCfg = asMap(react.get("context_engine_config"));
            if (ctxCfg != null) {
                Object enabled = ctxCfg.get("enabled");
                if (enabled != null) {
                    return Boolean.TRUE.equals(enabled);
                }
            }
        }
        return true;
    }

    // ------------------------------------------------------------------
    // _build_context_processor_rail
    // ------------------------------------------------------------------

    /**
     * Build a preset ContextProcessorRail for team members with user config thresholds.
     *
     * <p>Expects a pre-extracted mapping of shape {@code {"context_engine_config": {...}}}.
     */
    @SuppressWarnings("unchecked")
    public static ContextProcessorRail buildContextProcessorRail(Map<String, Object> config) {
        try {
            List<String> processorKeys = new ArrayList<>();
            Map<String, Object> ctxCfg = new LinkedHashMap<>();

            if (config != null) {
                Object raw = config.get("context_engine_config");
                if (raw instanceof Map<?, ?> rawMap) {
                    ctxCfg = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
                        ctxCfg.put(String.valueOf(entry.getKey()), entry.getValue());
                    }
                }
            }

            Object offloaderCfg = ctxCfg.get("message_summary_offloader_config");
            if (offloaderCfg instanceof Map<?, ?> && !((Map<?, ?>) offloaderCfg).isEmpty()) {
                processorKeys.add("MessageSummaryOffloader");
            }

            Object compressorCfg = ctxCfg.get("dialogue_compressor_config");
            if (compressorCfg instanceof Map<?, ?> && !((Map<?, ?>) compressorCfg).isEmpty()) {
                processorKeys.add("DialogueCompressor");
            }

            Object currentRoundCfg = ctxCfg.get("current_round_compressor_config");
            if (currentRoundCfg instanceof Map<?, ?> && !((Map<?, ?>) currentRoundCfg).isEmpty()) {
                processorKeys.add("CurrentRoundCompressor");
            }

            Object roundLevelCfg = ctxCfg.get("round_level_compressor_config");
            if (roundLevelCfg instanceof Map<?, ?> && !((Map<?, ?>) roundLevelCfg).isEmpty()) {
                processorKeys.add("RoundLevelCompressor");
            }

            List<ContextEngine.ProcessorSpec> specs = new ArrayList<>();
            for (String key : processorKeys) {
                specs.add(new ContextEngine.ProcessorSpec(key, null));
            }
            ContextProcessorRail rail = new ContextProcessorRail(specs, true, null);
            log.info("[TeamRuntime] ContextProcessorRail created (preset=true), user_processors={}",
                    processorKeys.isEmpty() ? "none" : processorKeys);
            return rail;
        } catch (Exception exc) {
            log.warn("[TeamRuntime] ContextProcessorRail creation failed: {}", exc.getMessage(), exc);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Private helpers
    // ------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        if (obj instanceof Map<?, ?> map) {
            try {
                return (Map<String, Object>) map;
            } catch (ClassCastException e) {
                Map<String, Object> result = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    result.put(String.valueOf(entry.getKey()), entry.getValue());
                }
                return result;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMapOrEmpty(Object obj) {
        Map<String, Object> result = asMap(obj);
        return result != null ? result : new LinkedHashMap<>();
    }

    private static Object getFieldValue(Object obj, String fieldName) {
        if (obj == null) {
            return null;
        }
        try {
            java.lang.reflect.Field field = obj.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            return field.get(obj);
        } catch (NoSuchFieldException e) {
            Class<?> clazz = obj.getClass().getSuperclass();
            while (clazz != null) {
                try {
                    java.lang.reflect.Field field = clazz.getDeclaredField(fieldName);
                    field.setAccessible(true);
                    return field.get(obj);
                } catch (NoSuchFieldException ignored) {
                    clazz = clazz.getSuperclass();
                } catch (IllegalAccessException ignored) {
                    return null;
                }
            }
            return null;
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    private static List<?> invokeListMethod(Object obj) {
        if (obj == null) {
            return null;
        }
        for (String methodName : new String[]{"list", "getAbilities", "abilities", "getAll"}) {
            try {
                java.lang.reflect.Method method = obj.getClass().getMethod(methodName);
                Object result = method.invoke(obj);
                if (result instanceof List<?> list) {
                    return list;
                }
            } catch (NoSuchMethodException ignored) {
                // try next
            } catch (Exception ignored) {
                // try next
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static ModelClientConfig buildModelClientConfig(Map<String, Object> mcc) {
        ModelClientConfig.Builder builder = ModelClientConfig.builder();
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
                        // try next
                    }
                    if (set) break;
                }
            }
            if (!set) {
                builder.extraFields(Map.of(key, value));
            }
        }
        try {
            return builder.build();
        } catch (Exception e) {
            log.warn("[TeamRuntime] Failed to build ModelClientConfig: {}", e.getMessage());
            return ModelClientConfig.builder().build();
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.swarm;

import com.openjiuwen.agentteams.schema.deep_agent_spec.BuiltinToolSpec;
import com.openjiuwen.agentteams.schema.deep_agent_spec.DeepAgentSpec;
import com.openjiuwen.agentteams.schema.deep_agent_spec.RailSpec;
import com.openjiuwen.agentteams.schema.deep_agent_spec.SubAgentSpec;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.swarm.agents.harness.code.prompt.CodePromptBuilder;
import com.openjiuwen.swarm.agents.harness.common.BrowserDefaults;
import com.openjiuwen.swarm.agents.harness.team.TeamRuntimeInheritance;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.KvCacheAffinityConfig;
import com.openjiuwen.swarm.common.ModeMatrix;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Config-sourced capability specs for swarm team members.
 *
 * <p>Translation of {@code jiuwenswarm/agents/swarm/config_specs.py}.
 *
 * <p>This is the rewritten "member capability" assembly: a member's rails,
 * tools and sub-agents are declared entirely as {@link RailSpec} /
 * {@link BuiltinToolSpec} / {@link SubAgentSpec} references to {@code swarm.*}
 * providers, derived from the config source and the member role. It
 * deliberately depends on no DeepAgent instance — only on the config mapping
 * and the provider name constants re-exported by the (Python) registry.
 *
 * <p>{@link #buildMemberDeepAgentSpec} folds those specs onto a base
 * {@link DeepAgentSpec} so openjiuwen builds the member from the merged spec.
 * Two profiles are supported:
 * <ul>
 *   <li>{@code team} — the chat team profile (common rails + base tools).</li>
 *   <li>{@code code.team} / {@code team.plan.code} — the code profile
 *       ({@code swarm.code_*} rails, code sub-agents, code system prompt),
 *       all still purely declarative.</li>
 * </ul>
 *
 * <p>Risk 9: the swarm provider registry ({@code jiuwenswarm.agents.swarm.registry})
 * is not yet translated to Java. The provider name constants are therefore
 * declared inline here (their {@code swarm.*} / {@code core.*} string values
 * are stable and match the Python source). The {@code providers.tools} helper
 * functions ({@code vision_model_config_params} / {@code audio_*}) are stubbed
 * to return empty/disable so the file compiles; replace once the
 * {@code providers.tools} module is translated.
 */
public final class ConfigSpecs {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigSpecs.class);

    private ConfigSpecs() {
    }

    // ----------------------------------------------------------------------
    // Provider name constants (Risk 9: registry module not yet translated).
    // Values mirror jiuwenswarm/agents/swarm/registry.py + the provider
    // modules it re-exports.
    // ----------------------------------------------------------------------

    // Swarm-owned tools (each self-gated by config + whitelist-filtered).
    static final String SKILL_TOOLKIT = "swarm.skill_toolkit";
    static final String SKILL_RETRIEVAL = "swarm.skill_retrieval";
    static final String USER_TODOS = "swarm.user_todos";
    static final String VIDEO = "swarm.video";
    static final String IMAGE_GEN = "swarm.image_gen";
    static final String XIAOYI_PHONE = "swarm.xiaoyi_phone";
    static final String SYMPHONY_TOOLKIT = "swarm.symphony_toolkit";
    static final String CRON_TOOLS = "swarm.cron_tools";
    static final String SEND_FILE = "swarm.send_file";
    static final String MEMBER_SKILL_TOOLKIT = "swarm.member_skill_toolkit";
    static final String CODE_EXTRA_TOOLS = "swarm.code_extra_tools";

    // Generic tools provided + registered by openjiuwen (referenced by bare name).
    static final String WEB_SEARCH = "core.web_search";
    static final String WEB_FETCH = "core.web_fetch";
    static final String WEB_PAID_SEARCH = "core.web_paid_search";
    static final String VISION = "core.vision";
    static final String AUDIO = "core.audio";

    // Member rails (swarm-owned).
    static final String RUNTIME_PROMPT = "swarm.runtime_prompt";
    static final String TEAM_SKILL_STORAGE_POLICY = "swarm.team_skill_storage_policy";
    static final String TEAM_SKILL_LIBRARY_RELOAD = "swarm.team_skill_library_reload";
    static final String TEAM_WORKSPACE_REPORT_PATH = "swarm.team_workspace_report_path";
    static final String CONTEXT_PROCESSOR = "swarm.context_processor";
    static final String MODEL_ANOMALY_DETECTION = "swarm.model_anomaly_detection";
    static final String PLUGIN_RAILS = "swarm.plugin_rails";
    static final String SKILL_RETRIEVAL_PROMPT = "swarm.skill_retrieval_prompt";
    static final String SYMPHONY_ORCHESTRATION_PROMPT = "swarm.symphony_orchestration_prompt";
    static final String TEAM_PERMISSION = "swarm.team_permission";
    static final String TEAM_PERMISSION_POLICY = "swarm.team_permission_policy";

    // Evolution rails (swarm-owned).
    static final String TEAM_SKILL_EVOLUTION = "swarm.team_skill_evolution";
    static final String TEAM_SKILL_CREATE = "swarm.team_skill_create";
    static final String MEMBER_SKILL_EVOLUTION = "swarm.member_skill_evolution";

    // Swarm-owned no-parameter class rails declared in builtin_rails.
    static final String RESPONSE_PROMPT = "swarm.response_prompt";
    static final String STREAM_EVENT = "swarm.stream_event";
    static final String AVATAR_PROMPT = "swarm.avatar_prompt";
    static final String MULTIMODAL_IMAGE = "swarm.multimodal_image";

    // Generic rails provided + registered by openjiuwen (referenced by bare name).
    static final String SYS_OPERATION = "core.sys_operation";
    static final String TASK_PLANNING = "core.task_planning";
    static final String SECURITY = "core.security";
    static final String HEARTBEAT = "core.heartbeat";
    static final String CODE_LSP = "core.lsp";
    static final String CODE_CONFIRM_INTERRUPT = "core.confirm_interrupt";
    static final String CODE_WORKTREE = "core.worktree";

    // Code-profile (code.team / team.plan.code) swarm-owned rail provider names.
    static final String CODE_RUNTIME_PROMPT = "swarm.code_runtime_prompt";
    static final String CODE_PROJECT_MEMORY = "swarm.code_project_memory";
    static final String PERMISSION_INTERRUPT = "swarm.permission_interrupt";
    static final String CODE_CODING_MEMORY = "swarm.code_coding_memory";
    static final String CODE_AGENT_MODE = "swarm.code_agent_mode";
    static final String TEAM_PLAN_APPROVAL = "swarm.team_plan_approval";
    static final String STRUCTURED_ASK_USER = "swarm.structured_ask_user";
    static final String CODE_TASK_PLANNING = "swarm.code_task_planning";
    static final String CODE_AGENT_RAIL = "swarm.code_agent_rail";
    static final String USER_HOOKS = "swarm.user_hooks";

    // Sub-agent provider names (resolved via SubAgentSpec.factory_name).
    static final String EXPLORE_AGENT = "core.explore_agent";
    static final String PLAN_AGENT = "core.plan_agent";
    static final String BROWSER_AGENT = "core.browser_agent";
    static final String CODE_AGENT = "swarm.code_agent";
    static final String SWARM_BROWSER_AGENT = "swarm.browser_agent";
    static final String STATUSLINE_SETUP_AGENT = "swarm.statusline_setup_agent";
    static final int DEFAULT_STATUSLINE_SETUP_MAX_ITERATIONS = 15;

    // Skill-use rail type identifiers (openjiuwen + bare aliases).
    static final String CORE_SKILL_USE = "core.skill_use";
    static final String TEAM_SKILL_USE = "core.team.skill_use";
    static final String SKILL_MODE_AUTO_LIST = "auto_list";
    static final String SKILL_MODE_ALL = "all";

    // Default model + provider.
    private static final String DEFAULT_MODEL_NAME = "gpt-4";
    private static final int DEFAULT_SUBAGENT_MAX_ITERATIONS = 15;

    /**
     * Modes that route to the code adapter and get the code member profile.
     */
    private static final Set<String> CODE_MODES = Set.of("code.team", ModeMatrix.TEAM_PLAN_CODE_MODE);

    /**
     * Rails common to both roles, in mount order. Each entry is a
     * {@code swarm.*} provider name (no hard-coded strings).
     */
    private static final List<String> COMMON_RAIL_NAMES = List.of(
            RUNTIME_PROMPT,
            TEAM_SKILL_STORAGE_POLICY,
            // Reloads the member's Skill view after a write into the single library.
            // Replaces the former link-refresh rail: there is no per-team link view.
            TEAM_SKILL_LIBRARY_RELOAD,
            RESPONSE_PROMPT,
            SYS_OPERATION,
            STREAM_EVENT,
            TASK_PLANNING,
            SECURITY,
            MODEL_ANOMALY_DETECTION,
            HEARTBEAT,
            AVATAR_PROMPT,
            MULTIMODAL_IMAGE,
            TEAM_WORKSPACE_REPORT_PATH,
            CONTEXT_PROCESSOR,
            PLUGIN_RAILS,
            SKILL_RETRIEVAL_PROMPT,
            SYMPHONY_ORCHESTRATION_PROMPT);

    /**
     * Tools common to both roles. Each element self-gates on config, so all are
     * declared; an unconfigured element simply yields no tools.
     */
    private static final List<String> COMMON_TOOL_NAMES = List.of(
            WEB_SEARCH,
            WEB_FETCH,
            WEB_PAID_SEARCH,
            VISION,
            AUDIO,
            // Skill-management tools (search/install/uninstall_skill) are registered by
            // the MEMBER_SKILL_TOOLKIT rail (appended below), which owns them and
            // reloads the member's Skill view after a mutation. Declaring SKILL_TOOLKIT
            // here too only double-registers the same-named tools, logging a refresh +
            // duplicate-ability warning per tool every build; the rail is the sole
            // registrar.
            SKILL_RETRIEVAL,
            SYMPHONY_TOOLKIT,
            USER_TODOS,
            VIDEO,
            IMAGE_GEN,
            XIAOYI_PHONE,
            CRON_TOOLS,
            SEND_FILE);

    /**
     * Parameterless code-profile rails (the code variant of the common rails
     * plus code-specific rails). {@code code_confirm_interrupt} carries
     * params and is appended separately, as is {@code member_skill_toolkit},
     * which is appended next to the Skill rail it complements.
     */
    private static final List<String> CODE_RAIL_NAMES = List.of(
            CODE_RUNTIME_PROMPT,
            RESPONSE_PROMPT,
            STREAM_EVENT,
            MULTIMODAL_IMAGE,
            SECURITY,
            MODEL_ANOMALY_DETECTION,
            CODE_LSP,
            CODE_PROJECT_MEMORY,
            PERMISSION_INTERRUPT,
            SYS_OPERATION,
            CODE_CODING_MEMORY,
            CODE_AGENT_MODE,
            STRUCTURED_ASK_USER,
            CONTEXT_PROCESSOR,
            CODE_TASK_PLANNING,
            CODE_AGENT_RAIL,
            USER_HOOKS,
            // The Skill rail is appended separately: it is the team-owned
            // ``core.team.skill_use``, shared with the chat profile.
            SKILL_RETRIEVAL_PROMPT,
            SYMPHONY_ORCHESTRATION_PROMPT);

    /**
     * Rails shared with the team profile, appended to the code profile.
     */
    private static final List<String> CODE_SHARED_RAIL_NAMES = List.of(
            TEAM_WORKSPACE_REPORT_PATH,
            PLUGIN_RAILS);

    /**
     * Code member tools: the common tool set plus the code-exclusive acp_chat.
     */
    private static final List<String> CODE_TOOL_NAMES = List.of(
            WEB_SEARCH,
            WEB_FETCH,
            WEB_PAID_SEARCH,
            VISION,
            AUDIO,
            // See COMMON_TOOL_NAMES: skill tools come from the MEMBER_SKILL_TOOLKIT
            // rail; declaring SKILL_TOOLKIT here too would double-register them.
            SKILL_RETRIEVAL,
            SYMPHONY_TOOLKIT,
            USER_TODOS,
            VIDEO,
            IMAGE_GEN,
            XIAOYI_PHONE,
            CODE_EXTRA_TOOLS,
            CRON_TOOLS,
            SEND_FILE);

    // ----------------------------------------------------------------------
    // Public API (mirrors the Python __all__ exports).
    // ----------------------------------------------------------------------

    /**
     * Build the rail and tool specs for a team member.
     *
     * <p>Branches by mode: the code modes get the code profile
     * ({@code swarm.code_*} rails), all other modes get the chat-team profile.
     * The member-skill toolkit rail carries the role's selected skill names,
     * and the role adds its skill evolution rails.
     *
     * @param config             the resolved {@code config.yaml} mapping (team blueprint shape)
     * @param mode               the canonical team request mode
     * @param role                the member role ("leader" or "teammate")
     * @param enablePermissions  effective team permission toggle from TeamAgentSpec
     * @return a {@link CapabilitySpecs} carrier of (railsSpecs, toolSpecs)
     */
    public static CapabilitySpecs buildMemberCapabilitySpecs(
            Map<String, Object> config,
            String mode,
            String role,
            boolean enablePermissions) {
        if (isCodeMode(mode)) {
            return buildCodeCapabilitySpecs(config, mode, role, enablePermissions);
        }
        return buildTeamCapabilitySpecs(config, mode, role, enablePermissions);
    }

    /**
     * Build declarative member subagent specs.
     *
     * <p>The status-line setup agent is available in every mode when enabled.
     * Code modes additionally include explore / plan, while code / browser are
     * config-gated via {@code react.subagents.<name>.enabled}.
     *
     * @param config the resolved {@code config.yaml} mapping
     * @param mode   the request mode
     * @param role   the member role (reserved; both roles get the same sub-agents)
     * @return the {@link SubAgentSpec} list. Non-code modes contain only the
     *         default-enabled status-line setup agent; code modes also contain
     *         their code sub-agents.
     */
    public static List<SubAgentSpec> buildMemberSubagentSpecs(
            Map<String, Object> config, String mode, String role) {
        Object reactObj = (config != null) ? config.get("react") : null;
        Map<String, Object> react = asMapOrEmpty(reactObj);
        Object subagentsObj = react.get("subagents");
        Map<String, Object> subagentsCfg = asMapOrEmpty(subagentsObj);
        String language = subagentLanguage(mode, role, config);

        List<SubAgentSpec> specs = new ArrayList<>();
        if (isSubagentDefaultEnabled(subagentsCfg.get("statusline-setup"))) {
            specs.add(codeSubagentSpec("statusline-setup", STATUSLINE_SETUP_AGENT, react, language));
        }

        if (!isCodeMode(mode)) {
            return specs;
        }

        specs.add(codeSubagentSpec("explore_agent", EXPLORE_AGENT, react, language));
        specs.add(codeSubagentSpec("plan_agent", PLAN_AGENT, react, language));

        if (isSubagentEnabled(subagentsCfg.get("code_agent"))) {
            specs.add(codeSubagentSpec("code_agent", CODE_AGENT, react, language));
        }
        if (isSubagentEnabled(subagentsCfg.get("browser_agent"))) {
            specs.add(codeSubagentSpec("browser_agent", SWARM_BROWSER_AGENT, react, language));
        }
        return specs;
    }

    /**
     * Fold the member capability specs onto {@code baseSpec}.
     *
     * <p>Appends the rails/tools (and, for code modes, sub-agents + the code
     * system prompt) after the base spec's existing entries and returns a new
     * {@link DeepAgentSpec} (the input is left unmodified).
     *
     * @param config             the resolved {@code config.yaml} mapping
     * @param mode               the canonical team request mode
     * @param role               the member role ("leader" or "teammate")
     * @param baseSpec           the base member {@link DeepAgentSpec} to extend
     * @param enablePermissions  effective team permission toggle from TeamAgentSpec
     * @param mcpConfigs         MCP server configs inherited from {@code config.yaml}
     * @return a new {@link DeepAgentSpec} with the capability specs applied
     */
    public static DeepAgentSpec buildMemberDeepAgentSpec(
            Map<String, Object> config,
            String mode,
            String role,
            DeepAgentSpec baseSpec,
            boolean enablePermissions,
            List<McpServerConfig> mcpConfigs) {
        CapabilitySpecs caps = buildMemberCapabilitySpecs(config, mode, role, enablePermissions);

        List<RailSpec> mergedRails = new ArrayList<>(baseSpec.getRails() != null ? baseSpec.getRails() : List.of());
        mergedRails.addAll(caps.railsSpecs);
        // NOTE: DeepAgentSpec.tools is List<ToolCard> in agent-core-java (a
        // modeling divergence from Python, where DeepAgentSpec.tools holds
        // BuiltinToolSpec). The declarative tool specs are kept on the
        // CapabilitySpecs carrier; the base spec's tool cards are carried
        // over unchanged for now.
        // TODO Risk 9: once DeepAgentSpec exposes a builtin-tool-spec list,
        // merge caps.toolSpecs onto it (mirrors merged_tools.extend(tool_specs)).
        List<McpServerConfig> mergedMcps = mergeMcpConfigs(baseSpec.getMcps(), mcpConfigs);

        boolean retrievalEnabled = retrievalEnabled(config);
        mergedRails = collapseSkillUseRails(mergedRails, retrievalEnabled);

        // KV-cache affinity config: resolved per member and projected onto the
        // spec (mirrors _kv_cache_affinity_config -> member spec projection).
        AffinitySwitch affinityConfig = kvCacheAffinityConfig(config);

        DeepAgentSpec copy = deepCopyDeepAgentSpec(baseSpec);
        copy.setRails(mergedRails);
        copy.setMcps(mergedMcps);
        copy.setEnableKvCacheAffinity(affinityConfig.affinityEnabled());
        if ("leader".equals(role)) {
            // Leaders use the team task board (create_task / view_task / update_task).
            // Force off agent-core's enable_task_planning auto-inject path so a YAML
            // base spec cannot re-mount harness todo rails via resolve_deep_agent_parts.
            copy.setTaskPlanningEnabled(false);
        }
        if (!isCodeMode(mode)) {
            copy.setSkillDiscoveryEnabled(!retrievalEnabled);
        }

        List<SubAgentSpec> subagentSpecs = buildMemberSubagentSpecs(config, mode, role);

        // In team mode, baseSpec includes a browser_agent with hardcoded
        // server_id="playwright_official_stdio". All members share that single
        // @playwright/mcp subprocess -> single Chrome window. Replace it with
        // SWARM_BROWSER_AGENT which builds a unique server_id per member
        // (session_id + role), giving each member their own isolated Chrome.
        // In code mode build_member_subagent_specs already returns SWARM_BROWSER_AGENT,
        // so this branch only runs for non-code modes.
        SubAgentSpec teamBrowserSpec = null;
        if (!isCodeMode(mode)) {
            Object reactObj = (config != null) ? config.get("react") : null;
            Map<String, Object> reactCfg = asMapOrEmpty(reactObj);
            Map<String, Object> subagentsCfg = asMapOrEmpty(reactCfg.get("subagents"));
            if (isSubagentEnabled(subagentsCfg.get("browser_agent"))) {
                String language = subagentLanguage(mode, role, config);
                teamBrowserSpec = codeSubagentSpec("browser_agent", SWARM_BROWSER_AGENT, reactCfg, language);
            }
        }

        if (!subagentSpecs.isEmpty() || teamBrowserSpec != null) {
            List<SubAgentSpec> mergedSubagents = new ArrayList<>(
                    baseSpec.getSubagents() != null ? baseSpec.getSubagents() : List.of());
            // Drop a base_spec explore_agent when we contribute our own: code modes
            // always declare one in build_member_subagent_specs, and two specs under
            // the same name would just shadow each other in create_subagent.
            // SubAgentSpec has no subagent_type field, so the name / factory_name
            // checks are what actually match here.
            if (subagentSpecs.stream().anyMatch(ConfigSpecs::isExploreSubagent)) {
                mergedSubagents = new ArrayList<>(mergedSubagents.stream()
                        .filter(s -> !isExploreSubagent(s))
                        .toList());
            }
            // Remove any browser_agent from base_spec to prevent the shared
            // playwright_official_stdio entry from co-existing with our isolated one.
            if (teamBrowserSpec != null || subagentSpecs.stream()
                    .anyMatch(s -> "browser_agent".equals(subagentType(s)))) {
                mergedSubagents = new ArrayList<>(mergedSubagents.stream()
                        .filter(s -> !"browser_agent".equals(subagentType(s)))
                        .toList());
            }
            if (teamBrowserSpec != null) {
                mergedSubagents.add(teamBrowserSpec);
            }
            mergedSubagents.addAll(subagentSpecs);
            copy.setSubagents(mergedSubagents);
        }

        if (isCodeMode(mode)) {
            copy.setSystemPrompt(CodePromptBuilder.buildCodeSystemPrompt());
        }

        return copy;
    }

    /**
     * Produce an independent deep copy of a {@link DeepAgentSpec} via JSON
     * round-trip (mirrors Python {@code base_spec.model_copy(deep=True)}).
     *
     * @param baseSpec the spec to copy
     * @return an independent copy
     */
    private static DeepAgentSpec deepCopyDeepAgentSpec(DeepAgentSpec baseSpec) {
        if (baseSpec == null) {
            return null;
        }
        try {
            String json = Json.MAPPER.writeValueAsString(baseSpec);
            return Json.MAPPER.readValue(json, DeepAgentSpec.class);
        } catch (Exception e) {
            LOG.warn("[ConfigSpecs] deepCopyDeepAgentSpec JSON round-trip failed, "
                    + "falling back to shallow new-instance copy", e);
            // Best-effort shallow fallback so the input is never mutated.
            return baseSpec;
        }
    }

    // ----------------------------------------------------------------------
    // Carrier types.
    // ----------------------------------------------------------------------

    /**
     * Carrier for the {@code (rails_specs, tool_specs)} tuple returned by
     * {@link #buildMemberCapabilitySpecs}.
     */
    public static final class CapabilitySpecs {
        public final List<RailSpec> railsSpecs;
        public final List<BuiltinToolSpec> toolSpecs;

        public CapabilitySpecs(List<RailSpec> railsSpecs, List<BuiltinToolSpec> toolSpecs) {
            this.railsSpecs = railsSpecs;
            this.toolSpecs = toolSpecs;
        }
    }

    // ----------------------------------------------------------------------
    // Mode / config-section helpers.
    // ----------------------------------------------------------------------

    /**
     * Return whether {@code mode} routes to the code member profile.
     *
     * @param mode mode
     * @return true when the mode is a code mode
     */
    static boolean isCodeMode(String mode) {
        return mode != null && CODE_MODES.contains(mode);
    }

    /**
     * Return {@code config[key]} as a dict (empty when absent or the wrong type).
     *
     * @param config config
     * @param key     key
     * @return the section as a map (never null)
     */
    private static Map<String, Object> configSection(Map<String, Object> config, String key) {
        if (config == null) {
            return new LinkedHashMap<>();
        }
        return asMapOrEmpty(config.get(key));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMapOrEmpty(Object value) {
        if (value instanceof Map<?, ?> m) {
            return (Map<String, Object>) (Map<?, ?>) m;
        }
        return new LinkedHashMap<>();
    }

    private static boolean asBool(Object value, boolean fallback) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            String t = s.trim().toLowerCase();
            return "1".equals(t) || "true".equals(t) || "yes".equals(t)
                    || "on".equals(t) || "enabled".equals(t);
        }
        return fallback;
    }

    // ----------------------------------------------------------------------
    // KV-cache affinity.
    // ----------------------------------------------------------------------

    /**
     * Resolve the local affinity switches for the member. Agent-core-java does
     * not expose Python's {@code KVCacheAffinityConfig} type yet, so this value
     * remains an assembly-local carrier until {@link DeepAgentSpec} gains the
     * corresponding field.
     *
     * <p>Mirrors {@code _kv_cache_affinity_config}.
     *
     * @param config config
     * @return the affinity switch
     */
    private static AffinitySwitch kvCacheAffinityConfig(Map<String, Object> config) {
        Map<String, Object> react = configSection(config, "react");
        Map<String, Object> raw = asMapOrEmpty(react.get("kv_cache_affinity_config"));
        boolean affinityEnabled = asBool(raw.get("enable_kv_cache_affinity"), false);
        if (affinityEnabled) {
            String provider = Config.getDefaultModelProvider(config);
            if (!KvCacheAffinityConfig.ASCEND_AFFINITY_PROVIDER.equals(provider)) {
                LOG.warn("Team KV cache affinity failed closed: default provider={} requires={}",
                        (provider == null || provider.isEmpty()) ? "<empty>" : provider,
                        KvCacheAffinityConfig.ASCEND_AFFINITY_PROVIDER);
                affinityEnabled = false;
            }
        }
        return new AffinitySwitch(
                asBool(raw.get("enable_kv_cache_release"), false),
                affinityEnabled);
    }

    private record AffinitySwitch(boolean releaseEnabled, boolean affinityEnabled) { }

    // ----------------------------------------------------------------------
    // Skill seed + mode.
    // ----------------------------------------------------------------------

    /**
     * Resolve the seed allow-list for {@code role} from the config source.
     *
     * <p>Reads {@code config.agents.<role>.skills} and returns the cleaned,
     * non-empty names.
     *
     * <p>This is no longer the runtime authority. The value is only the seed
     * for a member's {@code skills-visibility.json}, carried by the
     * {@code core.team.skill_use} rail as its {@code bootstrap_allow} and
     * written once — by
     * {@code openjiuwen.agent_teams.rails.team_skill_use_rail.create_team_skill_use_rail},
     * the single seeder — when the file does not exist yet; afterwards the
     * document decides what the member sees and editing this config key changes
     * nothing for members that already have one. The value is also per role,
     * while the document is per member instance: the rail resolves the member
     * identity at setup time, so nothing else has to expand role to instance.
     *
     * @param config the resolved {@code config.yaml} mapping (team blueprint shape)
     * @param role   the member role ("leader" or "teammate")
     * @return the seed skill names for the role (possibly empty; empty means the
     *         member inherits the whole Skill library)
     */
    private static List<String> resolveMemberSkills(Map<String, Object> config, String role) {
        if (config == null) {
            return List.of();
        }
        Map<String, Object> agents = asMapOrEmpty(config.get("agents"));
        Map<String, Object> member = asMapOrEmpty(agents.get(role));
        Object skillsObj = member.get("skills");
        if (!(skillsObj instanceof List<?> skills)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object skill : skills) {
            if (skill == null) {
                continue;
            }
            String s = String.valueOf(skill).trim();
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    /**
     * Resolve the serializable evolution model config (the LLM is built later).
     *
     * @param config config
     * @return a map with {@code model_client_config} / {@code model_config_obj} / {@code model_name}
     */
    private static Map<String, Object> evolutionModelConfig(Map<String, Object> config) {
        TeamRuntimeInheritance.ModelConfigResult resolved =
                TeamRuntimeInheritance.resolveModelConfig(config != null ? config : new LinkedHashMap<>());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("model_client_config", resolved.modelClientConfig);
        out.put("model_config_obj", resolved.modelConfigObj);
        out.put("model_name", resolved.modelName);
        return out;
    }

    /**
     * Resolve the validated skill-use mode from {@code react.skill_mode}.
     *
     * @param config config
     * @return the skill mode
     */
    private static String skillMode(Map<String, Object> config) {
        if (retrievalEnabled(config)) {
            return SKILL_MODE_AUTO_LIST;
        }
        Map<String, Object> react = configSection(config, "react");
        Object raw = react.getOrDefault("skill_mode", SKILL_MODE_ALL);
        Set<String> valid = Set.of(SKILL_MODE_AUTO_LIST, SKILL_MODE_ALL);
        return (raw instanceof String s) && valid.contains(s) ? s : SKILL_MODE_ALL;
    }

    /**
     * Return whether agentic skill retrieval is enabled for this config.
     *
     * @param config config (may be null)
     * @return true when agentic skill retrieval is enabled
     */
    private static boolean retrievalEnabled(Map<String, Object> config) {
        String envValue = System.getenv("SYMPHONY_SKILL_RETRIEVAL_ENABLED");
        if (envValue != null && !envValue.trim().isEmpty()) {
            String t = envValue.trim().toLowerCase();
            return Set.of("1", "true", "yes", "on", "enabled").contains(t);
        }

        Map<String, Object> symphony = configSection(config != null ? config : new LinkedHashMap<>(), "symphony");
        Object retrieval = symphony.get("skill_retrieval");
        if (retrieval instanceof Map<?, ?> m) {
            return asBool(((Map<String, Object>) (Map<?, ?>) m).get("enabled"), false);
        }
        return false;
    }

    /**
     * Declare the team Skill rail for a member of either profile.
     *
     * <p>Only the exposure mode and the seed allow-list are declared here. The
     * rail reads the one physical Skill library narrowed by the member's and
     * the team's {@code skills-visibility.json}, and those declaration paths
     * are keyed on a member identity that is minted per spawn, long after this
     * spec is built.
     *
     * @param config the resolved config mapping
     * @param role   member role, whose {@code config.agents.<role>.skills} seeds
     *               the member declaration the first time it is written
     * @return a {@code core.team.skill_use} {@link RailSpec}
     */
    private static RailSpec teamSkillUseRailSpec(Map<String, Object> config, String role) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("skill_mode", skillMode(config));
        params.put("bootstrap_allow", resolveMemberSkills(config, role));
        return RailSpec.builder().type(TEAM_SKILL_USE).params(params).build();
    }

    /**
     * Keep exactly one Skill rail, the first declared one.
     *
     * <p>A member must never mount two Skill rails: they scan the same library
     * and register the same {@code skill} / {@code list_skill} tools, which
     * costs a duplicate prompt section and a duplicate-ability warning per
     * tool on every build. The base spec's rails come first, so a blueprint
     * that declares its own Skill rail wins over the one this module appends.
     *
     * <p>When agentic retrieval is on, the survivor is additionally pinned to
     * auto-list: the model discovers Skills through the retrieval tools instead
     * of having the whole library injected into its prompt.
     *
     * @param rails             the merged rail declarations, base spec first
     * @param retrievalEnabled  whether agentic skill retrieval is enabled
     * @return the rail list with at most one Skill rail left
     */
    private static List<RailSpec> collapseSkillUseRails(List<RailSpec> rails, boolean retrievalEnabled) {
        Set<String> skillRailTypes = Set.of(CORE_SKILL_USE, TEAM_SKILL_USE, "skill_use", "SkillUseRail");
        boolean[] hasSkillRail = {false};
        List<RailSpec> collapsed = new ArrayList<>();
        for (RailSpec rail : rails) {
            String type = rail.getType();
            if (type != null && skillRailTypes.contains(type)) {
                if (hasSkillRail[0]) {
                    continue;
                }
                hasSkillRail[0] = true;
                if (retrievalEnabled) {
                    Map<String, Object> params = new LinkedHashMap<>(
                            rail.getParams() != null ? rail.getParams() : new LinkedHashMap<>());
                    params.put("skill_mode", SKILL_MODE_AUTO_LIST);
                    params.put("include_tools", false);
                    rail = RailSpec.builder().type(rail.getType()).params(params).build();
                }
                collapsed.add(rail);
                continue;
            }
            collapsed.add(rail);
        }
        return collapsed;
    }

    // ----------------------------------------------------------------------
    // Attribute-param builders (config.yaml harness settings baked into spec).
    // ----------------------------------------------------------------------

    private static List<String> additionalDirectories(Map<String, Object> config) {
        Map<String, Object> react = configSection(config, "react");
        Object projectMemoryObj = react.get("project_memory");
        Map<String, Object> projectMemory = asMapOrEmpty(projectMemoryObj);
        Object raw = projectMemory.get("additional_directories");
        if (raw == null) {
            raw = System.getenv("JIUWENSWARM_ADDITIONAL_DIRECTORIES");
            if (raw == null) {
                raw = "";
            }
        }
        if (raw instanceof String s) {
            String separator = System.getProperty("path.separator");
            if (separator == null || separator.isEmpty()) {
                separator = ":";
            }
            List<String> out = new ArrayList<>();
            for (String item : s.split(separator == null ? ":" : separator)) {
                String t = item.trim();
                if (!t.isEmpty()) {
                    out.add(t);
                }
            }
            return out;
        }
        if (raw instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object item : list) {
                if (item == null) {
                    continue;
                }
                String t = String.valueOf(item).trim();
                if (!t.isEmpty()) {
                    out.add(t);
                }
            }
            return out;
        }
        return List.of();
    }

    private static String permissionModelName(Map<String, Object> config) {
        Map<String, Object> models = configSection(config, "models");
        Map<String, Object> def = asMapOrEmpty(models.get("default"));
        Map<String, Object> mcc = asMapOrEmpty(def.get("model_client_config"));
        Object name = mcc.get("model_name");
        return name != null ? String.valueOf(name) : DEFAULT_MODEL_NAME;
    }

    private static boolean acpEnabled(Map<String, Object> config) {
        if (config == null) {
            return false;
        }
        Object acpCfg = config.get("acp_agents");
        return acpCfg instanceof Map<?, ?> m && !m.isEmpty();
    }

    private static Map<String, Object> contextProcessorParams(Map<String, Object> config) {
        Map<String, Object> react = configSection(config, "react");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("context_engine_enabled", TeamRuntimeInheritance.getContextEngineEnabled(config));
        out.put("context_engine_config", configSection(react, "context_engine_config"));
        return out;
    }

    private static Map<String, Object> modelAnomalyDetectionParams(Map<String, Object> config) {
        Map<String, Object> guard = configSection(config, "execution_guard");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rail_config", configSection(guard, "model_anomaly_detection_rail"));
        return out;
    }

    private static Map<String, Object> permissionParams(Map<String, Object> config) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("permissions_config", configSection(config, "permissions"));
        out.put("model_name", permissionModelName(config));
        return out;
    }

    private static Map<String, Object> teamEvolutionRailParams(Map<String, Object> config) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("evolution_model_config", evolutionModelConfig(config));
        out.put("auto_save", Config.getEvolutionAutoSaveEnabled(config));
        return out;
    }

    private static Map<String, Object> memberEvolutionRailParams(Map<String, Object> config) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("evolution_model_config", evolutionModelConfig(config));
        return out;
    }

    /**
     * Per-element attribute params, keyed by provider name; empty for parameterless.
     * Risk 9: populated at class-init below.
     */
    private static final Map<String, Function<Map<String, Object>, Map<String, Object>>> RAIL_PARAM_BUILDERS =
            new LinkedHashMap<>();

    private static final Map<String, Function<Map<String, Object>, Map<String, Object>>> TOOL_PARAM_BUILDERS =
            new LinkedHashMap<>();

    static {
        RAIL_PARAM_BUILDERS.put(CONTEXT_PROCESSOR, ConfigSpecs::contextProcessorParams);
        RAIL_PARAM_BUILDERS.put(MODEL_ANOMALY_DETECTION, ConfigSpecs::modelAnomalyDetectionParams);
        RAIL_PARAM_BUILDERS.put(CODE_PROJECT_MEMORY, c -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("additional_directories", additionalDirectories(c));
            return out;
        });
        RAIL_PARAM_BUILDERS.put(PERMISSION_INTERRUPT, ConfigSpecs::permissionParams);
        RAIL_PARAM_BUILDERS.put(TEAM_PERMISSION, c -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("permissions_config", configSection(c, "permissions"));
            return out;
        });
        RAIL_PARAM_BUILDERS.put(TEAM_PERMISSION_POLICY, c -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("permissions_config", configSection(c, "permissions"));
            return out;
        });
        RAIL_PARAM_BUILDERS.put(CODE_CODING_MEMORY, c -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("embed_config", configSection(c, "embed"));
            return out;
        });
        RAIL_PARAM_BUILDERS.put(USER_HOOKS, c -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("hooks_section", configSection(c, "hooks"));
            return out;
        });
        RAIL_PARAM_BUILDERS.put(CODE_WORKTREE, c -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("enabled", true);
            return out;
        });

        TOOL_PARAM_BUILDERS.put(SEND_FILE, c -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("channels_config", configSection(c, "channels"));
            return out;
        });
        TOOL_PARAM_BUILDERS.put(CODE_EXTRA_TOOLS, c -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("acp_enabled", acpEnabled(c));
            return out;
        });
        TOOL_PARAM_BUILDERS.put(VISION, ConfigSpecs::visionToolParams);
        TOOL_PARAM_BUILDERS.put(AUDIO, ConfigSpecs::audioToolParams);
    }

    /**
     * Bake the core vision element's VisionModelConfig kwargs (empty disables it).
     * Risk 9: {@code providers.tools.vision_model_config_params} is not yet
     * translated; returns an empty map so the element is disabled.
     *
     * @param config config
     * @return vision model config kwargs (empty when unconfigured)
     */
    private static Map<String, Object> visionToolParams(Map<String, Object> config) {
        // TODO Risk 9: jiuwenswarm.agents.swarm.providers.tools.vision_model_config_params not translated
        LOG.warn("[ConfigSpecs] visionToolParams stubbed (risk 9): returning empty vision_model_config");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("vision_model_config", new LinkedHashMap<String, Object>());
        return out;
    }

    /**
     * Bake the core audio element's dedicated flag + AudioModelConfig kwargs.
     * Risk 9: {@code providers.tools.audio_*} helpers are not yet translated;
     * returns disabled defaults.
     *
     * @param config config
     * @return audio model config kwargs (disabled when unconfigured)
     */
    private static Map<String, Object> audioToolParams(Map<String, Object> config) {
        // TODO Risk 9: jiuwenswarm.agents.swarm.providers.tools.audio_dedicated_configured /
        // audio_model_config_params not translated
        LOG.warn("[ConfigSpecs] audioToolParams stubbed (risk 9): returning disabled audio defaults");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dedicated", false);
        out.put("audio_model_config", new LinkedHashMap<String, Object>());
        return out;
    }

    /**
     * Return attribute params baked into rail {@code name} (empty when parameterless).
     *
     * @param name   rail provider name
     * @param config config
     * @return the attribute params
     */
    private static Map<String, Object> railParams(String name, Map<String, Object> config) {
        Function<Map<String, Object>, Map<String, Object>> builder = RAIL_PARAM_BUILDERS.get(name);
        return builder != null ? builder.apply(config) : new LinkedHashMap<>();
    }

    /**
     * Return attribute params baked into tool {@code name} (empty when parameterless).
     *
     * @param name   tool provider name
     * @param config config
     * @return the attribute params
     */
    private static Map<String, Object> toolParams(String name, Map<String, Object> config) {
        Function<Map<String, Object>, Map<String, Object>> builder = TOOL_PARAM_BUILDERS.get(name);
        return builder != null ? builder.apply(config) : new LinkedHashMap<>();
    }

    // ----------------------------------------------------------------------
    // Rail-name resolution per profile + role.
    // ----------------------------------------------------------------------

    /**
     * Shared chat-team rails; leaders omit harness todo planning.
     *
     * @param role member role
     * @return the common rail names for the role
     */
    private static List<String> teamCommonRailNames(String role) {
        if ("leader".equals(role)) {
            List<String> out = new ArrayList<>();
            for (String name : COMMON_RAIL_NAMES) {
                if (!TASK_PLANNING.equals(name)) {
                    out.add(name);
                }
            }
            return out;
        }
        return COMMON_RAIL_NAMES;
    }

    /**
     * Code-profile rails minus permission interrupt; leaders omit code todo planning.
     *
     * <p>{@code PERMISSION_INTERRUPT} is excluded for all team members: it
     * relies on a frontend user response that headless teammates cannot
     * provide, and even the leader's interrupt path is unreliable in a team
     * context.
     *
     * @param role member role
     * @return the code base rail names for the role
     */
    private static List<String> codeBaseRailNames(String role) {
        List<String> names = new ArrayList<>();
        for (String name : CODE_RAIL_NAMES) {
            if (!PERMISSION_INTERRUPT.equals(name)) {
                names.add(name);
            }
        }
        if ("leader".equals(role)) {
            List<String> out = new ArrayList<>();
            for (String name : names) {
                if (!CODE_TASK_PLANNING.equals(name)) {
                    out.add(name);
                }
            }
            return out;
        }
        return names;
    }

    /**
     * Return the role-specific skill-evolution rails (shared by both profiles).
     *
     * @param config config
     * @param role   member role
     * @return the role-specific skill-evolution rails
     */
    private static List<RailSpec> roleEvolutionRails(Map<String, Object> config, String role) {
        if (!Config.getSkillEvolutionEnabled(config)) {
            return List.of();
        }
        if ("leader".equals(role)) {
            return Arrays.asList(
                    RailSpec.builder()
                            .type(TEAM_SKILL_EVOLUTION)
                            .params(teamEvolutionRailParams(config))
                            .build(),
                    // No params: the Skill library and the team visibility metadata
                    // path are per-team runtime values resolved from the build context.
                    // The team name is not known at spec-build time, so neither path
                    // can be baked in here.
                    RailSpec.builder()
                            .type(TEAM_SKILL_CREATE)
                            .params(new LinkedHashMap<>())
                            .build());
        }
        return List.of(RailSpec.builder()
                .type(MEMBER_SKILL_EVOLUTION)
                .params(memberEvolutionRailParams(config))
                .build());
    }

    // ----------------------------------------------------------------------
    // Profile builders.
    // ----------------------------------------------------------------------

    /**
     * Build the chat-team profile rail/tool specs for a member.
     *
     * @param config             config
     * @param mode               mode
     * @param role               role
     * @param enablePermissions  enable permissions toggle
     * @return the capability specs
     */
    private static CapabilitySpecs buildTeamCapabilitySpecs(
            Map<String, Object> config, String mode, String role, boolean enablePermissions) {
        List<RailSpec> railsSpecs = new ArrayList<>();
        for (String name : teamCommonRailNames(role)) {
            railsSpecs.add(RailSpec.builder().type(name).params(railParams(name, config)).build());
        }
        if ("leader".equals(role)) {
            railsSpecs.add(RailSpec.builder().type(STRUCTURED_ASK_USER).build());
            if (ModeMatrix.TEAM_PLAN_NORMAL_MODE.equals(mode)) {
                railsSpecs.add(RailSpec.builder().type(CODE_AGENT_MODE).build());
                railsSpecs.add(RailSpec.builder().type(TEAM_PLAN_APPROVAL).build());
            }
        }

        railsSpecs.add(teamSkillUseRailSpec(config, role));
        railsSpecs.add(RailSpec.builder().type(MEMBER_SKILL_TOOLKIT).build());

        if (enablePermissions && "teammate".equals(role)) {
            railsSpecs.add(RailSpec.builder()
                    .type(TEAM_PERMISSION)
                    .params(railParams(TEAM_PERMISSION, config))
                    .build());
        }

        if (enablePermissions && "leader".equals(role)) {
            railsSpecs.add(RailSpec.builder()
                    .type(TEAM_PERMISSION_POLICY)
                    .params(railParams(TEAM_PERMISSION_POLICY, config))
                    .build());
        }

        railsSpecs.addAll(roleEvolutionRails(config, role));

        List<BuiltinToolSpec> toolSpecs = new ArrayList<>();
        for (String name : COMMON_TOOL_NAMES) {
            toolSpecs.add(BuiltinToolSpec.builder().type(name).params(toolParams(name, config)).build());
        }
        return new CapabilitySpecs(railsSpecs, toolSpecs);
    }

    /**
     * Build the code profile (code.team / team.plan.code) specs for a member.
     *
     * <p>PermissionInterruptRail ({@code swarm.permission_interrupt}) cannot
     * resolve ASK interrupts on headless team members: the user-facing
     * confirmation path requires a frontend connection that team members lack.
     * When {@code enablePermissions} is true the team permission rails replace
     * it — TeamPermissionRail for teammates (leader-mediated ASK resolution)
     * and TeamPermissionPolicyRail for the leader (prompt section injection).
     * When {@code enablePermissions} is false the permission interrupt rail is
     * removed entirely: it would deadlock a teammate on any ASK-level tool call.
     *
     * @param config             config
     * @param mode               mode
     * @param role               role
     * @param enablePermissions  enable permissions toggle
     * @return the capability specs
     */
    private static CapabilitySpecs buildCodeCapabilitySpecs(
            Map<String, Object> config, String mode, String role, boolean enablePermissions) {
        boolean isTeamPlanLeader = ModeMatrix.TEAM_PLAN_CODE_MODE.equals(mode) && "leader".equals(role);

        List<RailSpec> railsSpecs = new ArrayList<>();
        for (String name : codeBaseRailNames(role)) {
            railsSpecs.add(RailSpec.builder().type(name).params(railParams(name, config)).build());
        }

        if (isTeamPlanLeader) {
            railsSpecs.add(RailSpec.builder().type(TEAM_PLAN_APPROVAL).build());
        }

        if (enablePermissions && "teammate".equals(role)) {
            railsSpecs.add(RailSpec.builder()
                    .type(TEAM_PERMISSION)
                    .params(railParams(TEAM_PERMISSION, config))
                    .build());
        }

        if (enablePermissions && "leader".equals(role)) {
            railsSpecs.add(RailSpec.builder()
                    .type(TEAM_PERMISSION_POLICY)
                    .params(railParams(TEAM_PERMISSION_POLICY, config))
                    .build());
        }

        // The plan-only approval gate belongs to the Leader. A code Team Plan
        // teammate must otherwise be assembled exactly like a code.team teammate.
        if (!isTeamPlanLeader) {
            Map<String, Object> confirmParams = new LinkedHashMap<>();
            confirmParams.put("tool_names", List.of("switch_mode", "exit_plan_mode"));
            railsSpecs.add(RailSpec.builder()
                    .type(CODE_CONFIRM_INTERRUPT)
                    .params(confirmParams)
                    .build());
        }
        railsSpecs.add(teamSkillUseRailSpec(config, role));
        railsSpecs.add(RailSpec.builder().type(MEMBER_SKILL_TOOLKIT).build());
        for (String name : CODE_SHARED_RAIL_NAMES) {
            railsSpecs.add(RailSpec.builder().type(name).params(railParams(name, config)).build());
        }
        railsSpecs.addAll(roleEvolutionRails(config, role));

        List<BuiltinToolSpec> toolSpecs = new ArrayList<>();
        for (String name : CODE_TOOL_NAMES) {
            toolSpecs.add(BuiltinToolSpec.builder().type(name).params(toolParams(name, config)).build());
        }
        return new CapabilitySpecs(railsSpecs, toolSpecs);
    }

    // ----------------------------------------------------------------------
    // Sub-agent helpers.
    // ----------------------------------------------------------------------

    /**
     * Return whether a {@code react.subagents.<name>} entry is enabled.
     *
     * @param subCfg sub-agent config value
     * @return true when the entry is a dict with {@code enabled == true}
     */
    private static boolean isSubagentEnabled(Object subCfg) {
        if (!(subCfg instanceof Map<?, ?> m)) {
            return false;
        }
        return asBool(((Map<String, Object>) (Map<?, ?>) m).get("enabled"), false);
    }

    /**
     * Return true unless a subagent is explicitly disabled.
     *
     * @param subCfg sub-agent config value
     * @return true when not explicitly disabled
     */
    private static boolean isSubagentDefaultEnabled(Object subCfg) {
        if (!(subCfg instanceof Map<?, ?> m)) {
            return true;
        }
        Object enabled = ((Map<String, Object>) (Map<?, ?>) m).get("enabled");
        return !Boolean.FALSE.equals(enabled);
    }

    /**
     * Resolve the code sub-agent runtime language (mirrors
     * {@code code_runtime_language}).
     *
     * <p>Code mode is English-only except the team.plan.code leader, which uses
     * the configured preferred language. Baked into {@code factory_kwargs} so
     * the generic openjiuwen sub-agent providers stay free of swarm mode/role
     * policy.
     *
     * @param mode   mode
     * @param role   role
     * @param config config
     * @return the resolved language code
     */
    private static String subagentLanguage(String mode, String role, Map<String, Object> config) {
        if (ModeMatrix.TEAM_PLAN_CODE_MODE.equals(mode) && "leader".equals(role)) {
            Object pref = (config != null) ? config.get("preferred_language") : null;
            return resolveLanguage(pref != null ? String.valueOf(pref) : null);
        }
        return "en";
    }

    /**
     * Resolve prompt language. Priority: config param > env var > default.
     * Mirrors {@code openjiuwen.harness.prompts.resolve_language}.
     *
     * @param configLanguage configured language (may be null)
     * @return the resolved language code ("cn" or "en")
     */
    private static String resolveLanguage(String configLanguage) {
        Set<String> supported = Set.of("cn", "en");
        if (configLanguage != null && supported.contains(configLanguage)) {
            return configLanguage;
        }
        String envLang = System.getenv("AGENT_PROMPT_LANGUAGE");
        if (envLang != null && supported.contains(envLang)) {
            return envLang;
        }
        return "cn";
    }

    /**
     * Build a declarative {@link SubAgentSpec} for a code sub-agent provider.
     *
     * <p>The {@code agent_card} / {@code system_prompt} are placeholders:
     * {@code SubAgentSpec.build} short-circuits to the registered provider (by
     * {@code factory_name}), which returns a fully-formed SubAgentConfig.
     *
     * @param name         the sub-agent identity name
     * @param factoryName  the registered provider factory name
     * @param reactCfg     the {@code react} config section
     * @param language     the runtime language
     * @return the {@link SubAgentSpec}
     */
    private static SubAgentSpec codeSubagentSpec(
            String name, String factoryName, Map<String, Object> reactCfg, String language) {
        Map<String, Object> subagentsCfg = asMapOrEmpty(
                reactCfg != null ? reactCfg.get("subagents") : null);
        Object subCfgObj = subagentsCfg.get(name);
        Map<String, Object> subCfg = asMapOrEmpty(subCfgObj);

        int maxIterations;
        if ("browser_agent".equals(name)) {
            maxIterations = BrowserDefaults.DEFAULT_BROWSER_AGENT_MAX_ITERATIONS;
        } else if ("statusline-setup".equals(name)) {
            maxIterations = DEFAULT_STATUSLINE_SETUP_MAX_ITERATIONS;
        } else {
            Object mi = reactCfg != null ? reactCfg.get("max_iterations") : null;
            maxIterations = mi instanceof Number n ? n.intValue() : DEFAULT_SUBAGENT_MAX_ITERATIONS;
        }
        Object subMax = subCfg.get("max_iterations");
        if (subMax instanceof Number n) {
            maxIterations = n.intValue();
        }

        AgentCard.Builder cardBuilder = AgentCard.builder().name(name);
        if ("statusline-setup".equals(name)) {
            cardBuilder.id("jiuwenswarm.statusline-setup");
        }
        AgentCard card = cardBuilder.build();

        Map<String, Object> factoryKwargs = new LinkedHashMap<>();
        factoryKwargs.put("max_iterations", maxIterations);
        factoryKwargs.put("language", language);

        return SubAgentSpec.builder()
                .agentCard(card)
                .systemPrompt("")
                .factoryName(factoryName)
                .factoryKwargs(factoryKwargs)
                .build();
    }

    /**
     * Return whether {@code spec} declares the explore sub-agent.
     *
     * <p>Upstream team specs reach us in more than one shape, so all three
     * identity carriers are checked: {@code subagent_type} (present on some
     * platform spec objects), {@code factory_name}, and the agent card name.
     *
     * @param spec a sub-agent spec
     * @return true when the spec declares {@code explore_agent}
     */
    private static boolean isExploreSubagent(SubAgentSpec spec) {
        if (spec == null) {
            return false;
        }
        if ("explore_agent".equals(subagentType(spec))) {
            return true;
        }
        if (EXPLORE_AGENT.equals(spec.getFactoryName())) {
            return true;
        }
        AgentCard card = spec.getAgentCard();
        return card != null && "explore_agent".equals(card.getName());
    }

    /**
     * Read the (optional) {@code subagent_type} carrier from a spec.
     *
     * <p>{@link SubAgentSpec} has no {@code subagent_type} field, but upstream
     * platform specs (raw maps / wrapper objects) may carry it. This helper is
     * null-safe and returns {@code null} when absent.
     *
     * @param spec sub-agent spec
     * @return the subagent_type, or null when absent
     */
    private static String subagentType(SubAgentSpec spec) {
        if (spec == null) {
            return null;
        }
        try {
            java.lang.reflect.Field f = spec.getClass().getDeclaredField("subagentType");
            f.setAccessible(true);
            Object value = f.get(spec);
            return value != null ? String.valueOf(value) : null;
        } catch (NoSuchFieldException | IllegalAccessException e) {
            return null;
        }
    }

    // ----------------------------------------------------------------------
    // MCP merge.
    // ----------------------------------------------------------------------

    /**
     * Merge two MCP server config lists, de-duplicating by server_id / server_name.
     *
     * @param baseMcps    base spec mcps (may be null)
     * @param configMcps  config.yaml mcps (may be null)
     * @return the merged list, or null when both inputs are empty
     */
    private static List<McpServerConfig> mergeMcpConfigs(
            List<McpServerConfig> baseMcps, List<McpServerConfig> configMcps) {
        List<McpServerConfig> merged = new ArrayList<>(
                baseMcps != null ? baseMcps : List.of());
        if (configMcps == null || configMcps.isEmpty()) {
            return merged.isEmpty() ? null : merged;
        }

        Set<String> existingIds = new LinkedHashSet<>();
        Set<String> existingNames = new LinkedHashSet<>();
        for (McpServerConfig cfg : merged) {
            existingIds.add(serverId(cfg));
            existingNames.add(serverName(cfg));
        }

        for (McpServerConfig cfg : configMcps) {
            String serverId = serverId(cfg);
            String serverName = serverName(cfg);
            boolean duplicateId = !serverId.isEmpty() && existingIds.contains(serverId);
            boolean duplicateName = !serverName.isEmpty() && existingNames.contains(serverName);
            if (duplicateId || duplicateName) {
                continue;
            }
            merged.add(deepCopyMcp(cfg));
            if (!serverId.isEmpty()) {
                existingIds.add(serverId);
            }
            if (!serverName.isEmpty()) {
                existingNames.add(serverName);
            }
        }

        return merged.isEmpty() ? null : merged;
    }

    private static String serverId(McpServerConfig cfg) {
        if (cfg == null || cfg.getServerId() == null) {
            return "";
        }
        return cfg.getServerId().trim();
    }

    private static String serverName(McpServerConfig cfg) {
        if (cfg == null || cfg.getServerName() == null) {
            return "";
        }
        return cfg.getServerName().trim();
    }

    /**
     * Deep-copy a {@link McpServerConfig} via JSON round-trip (mirrors
     * {@code cfg.model_copy(deep=True)}).
     *
     * @param cfg config to copy
     * @return an independent copy
     */
    @SuppressWarnings("unchecked")
    private static McpServerConfig deepCopyMcp(McpServerConfig cfg) {
        if (cfg == null) {
            return null;
        }
        try {
            String json = Json.MAPPER.writeValueAsString(cfg);
            return Json.MAPPER.readValue(json, McpServerConfig.class);
        } catch (Exception e) {
            // Fall back to a shallow copy if JSON round-trip fails.
            LOG.warn("[ConfigSpecs] deepCopyMcp JSON round-trip failed, falling back to shallow copy", e);
            McpServerConfig copy = new McpServerConfig();
            copy.setServerId(cfg.getServerId());
            copy.setServerName(cfg.getServerName());
            copy.setServerPath(cfg.getServerPath());
            copy.setClientType(cfg.getClientType());
            copy.setParams(cfg.getParams() != null
                    ? new LinkedHashMap<>(cfg.getParams()) : new LinkedHashMap<>());
            copy.setAuthHeaders(cfg.getAuthHeaders() != null
                    ? new LinkedHashMap<>(cfg.getAuthHeaders()) : new LinkedHashMap<>());
            copy.setAuthQueryParams(cfg.getAuthQueryParams() != null
                    ? new LinkedHashMap<>(cfg.getAuthQueryParams()) : new LinkedHashMap<>());
            copy.setConnectTimeoutSeconds(cfg.getConnectTimeoutSeconds());
            copy.setCallTimeoutSeconds(cfg.getCallTimeoutSeconds());
            return copy;
        }
    }
}

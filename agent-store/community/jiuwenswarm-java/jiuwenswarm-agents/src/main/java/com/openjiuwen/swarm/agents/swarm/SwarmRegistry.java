/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.swarm;

import com.openjiuwen.swarm.agents.swarm.providers.BuiltinRails;
import com.openjiuwen.swarm.agents.swarm.providers.CodeSubagents;
import com.openjiuwen.swarm.agents.swarm.providers.RuntimeTools;
import com.openjiuwen.swarm.agents.swarm.providers.Skills;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Central registration for swarm capability providers and rail types.
 *
 * <p>Java translation of {@code jiuwenswarm/agents/swarm/registry.py}.
 *
 * <p>Risk 3: "swarm/registry.py 的 manifest 注册机制 你确认好java的接口"
 * The Python module uses openjiuwen's manifest registration APIs
 * ({@code register_from_catalog}, {@code ensure_harness_elements_registered},
 * {@code register_build_context_factory}) which do NOT exist in agent-core-java
 * yet. The {@link #registerSwarmProviders()} method is a stub that logs a
 * warning; the provider name constants are preserved for {@link ConfigSpecs}
 * and {@link SwarmAssembly} to reference.
 */
public final class SwarmRegistry {

    private static final Logger log = LoggerFactory.getLogger(SwarmRegistry.class);

    private SwarmRegistry() {
    }

    private static boolean registered = false;

    // ------------------------------------------------------------------
    // Swarm-owned tool provider names
    // ------------------------------------------------------------------

    public static final String SKILL_TOOLKIT = "swarm.skill_toolkit";
    public static final String SKILL_RETRIEVAL = "swarm.skill_retrieval";
    public static final String USER_TODOS = "swarm.user_todos";
    public static final String VIDEO = "swarm.video";
    public static final String IMAGE_GEN = "swarm.image_gen";
    public static final String XIAOYI_PHONE = "swarm.xiaoyi_phone";
    public static final String SYMPHONY_TOOLKIT = "swarm.symphony_toolkit";
    public static final String CRON_TOOLS = RuntimeTools.CRON_TOOLS;
    public static final String SEND_FILE = RuntimeTools.SEND_FILE;
    public static final String MEMBER_SKILL_TOOLKIT = Skills.MEMBER_SKILL_TOOLKIT;

    // ------------------------------------------------------------------
    // Generic tools provided by openjiuwen (referenced by bare name)
    // ------------------------------------------------------------------

    public static final String WEB_SEARCH = "core.web_search";
    public static final String WEB_FETCH = "core.web_fetch_webpage";
    public static final String WEB_PAID_SEARCH = "core.web_paid_search";
    public static final String VISION = "core.vision";
    public static final String AUDIO = "core.audio";

    // ------------------------------------------------------------------
    // Member rail provider names
    // ------------------------------------------------------------------

    public static final String RUNTIME_PROMPT = "swarm.runtime_prompt";
    public static final String TEAM_SKILL_STORAGE_POLICY = "swarm.team_skill_storage_policy";
    public static final String TEAM_SKILL_LIBRARY_RELOAD = "swarm.team_skill_library_reload";
    public static final String TEAM_WORKSPACE_REPORT_PATH = "swarm.team_workspace_report_path";
    public static final String CONTEXT_PROCESSOR = "swarm.context_processor";
    public static final String MODEL_ANOMALY_DETECTION = "swarm.model_anomaly_detection";
    public static final String PLUGIN_RAILS = "swarm.plugin_rails";
    public static final String SKILL_RETRIEVAL_PROMPT = "swarm.skill_retrieval_prompt";
    public static final String SYMPHONY_ORCHESTRATION_PROMPT = "swarm.symphony_orchestration_prompt";
    public static final String TEAM_PERMISSION = "swarm.team_permission";
    public static final String TEAM_PERMISSION_POLICY = "swarm.team_permission_policy";

    // ------------------------------------------------------------------
    // Evolution rail provider names
    // ------------------------------------------------------------------

    public static final String TEAM_SKILL_EVOLUTION = "swarm.team_skill_evolution";
    public static final String TEAM_SKILL_CREATE = "swarm.team_skill_create";
    public static final String MEMBER_SKILL_EVOLUTION = "swarm.member_skill_evolution";
    public static final String EVOLUTION_INTERRUPT = "swarm.evolution_interrupt";

    // ------------------------------------------------------------------
    // Code-profile rail provider names
    // ------------------------------------------------------------------

    public static final String CODE_EXTRA_TOOLS = "swarm.code_extra_tools";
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

    // ------------------------------------------------------------------
    // Sub-agent provider names
    // ------------------------------------------------------------------

    public static final String EXPLORE_AGENT = "core.explore_agent";
    public static final String PLAN_AGENT = "core.plan_agent";
    public static final String BROWSER_AGENT = "core.browser_agent";
    public static final String CODE_AGENT = CodeSubagents.CODE_AGENT;
    public static final int DEFAULT_STATUSLINE_SETUP_MAX_ITERATIONS = CodeSubagents.DEFAULT_STATUSLINE_SETUP_MAX_ITERATIONS;
    public static final String STATUSLINE_SETUP_AGENT = CodeSubagents.STATUSLINE_SETUP_AGENT;
    public static final String SWARM_BROWSER_AGENT = CodeSubagents.SWARM_BROWSER_AGENT;

    // ------------------------------------------------------------------
    // Builtin rail provider names
    // ------------------------------------------------------------------

    public static final String RESPONSE_PROMPT = BuiltinRails.RESPONSE_PROMPT;
    public static final String STREAM_EVENT = BuiltinRails.STREAM_EVENT;
    public static final String AVATAR_PROMPT = BuiltinRails.AVATAR_PROMPT;
    public static final String MULTIMODAL_IMAGE = BuiltinRails.MULTIMODAL_IMAGE;

    // ------------------------------------------------------------------
    // Generic rails provided by openjiuwen
    // ------------------------------------------------------------------

    public static final String SYS_OPERATION = "core.sys_operation";
    public static final String TASK_PLANNING = "core.task_planning";
    public static final String SUBAGENT = "core.subagent";
    public static final String SECURITY = "core.security";
    public static final String HEARTBEAT = "core.heartbeat";
    public static final String CODE_LSP = "core.lsp";
    public static final String CODE_CONFIRM_INTERRUPT = "core.confirm_interrupt";
    public static final String CODE_WORKTREE = "core.worktree";

    // ------------------------------------------------------------------
    // Registration
    // ------------------------------------------------------------------

    /**
     * Register all swarm providers and rail types with openjiuwen (idempotent).
     *
     * <p>Risk 3: the manifest registration mechanism is not yet available in
     * agent-core-java. This method is a stub that logs a warning. The provider
     * name constants above are still available for reference.
     */
    public static void registerSwarmProviders() {
        if (registered) {
            return;
        }
        // TODO Risk 3: register_from_catalog(), ensure_harness_elements_registered(),
        // register_build_context_factory() — manifest registration not available in agent-core-java
        log.warn("[swarm.registry] registerSwarmProviders stubbed (risk 3) — " +
                "manifest registration mechanism not yet available in agent-core-java");
        registered = true;
    }

    /**
     * Reset registration state (for testing).
     */
    public static void resetRegistration() {
        registered = false;
    }

    /**
     * Rebuild a SwarmBuildContext from a serializable seed.
     *
     * <p>Sources the non-serializable handles from the receiving process:
     * {@code config} from this process's {@code config.yaml} and the
     * process-level Team trajectory span processor.
     *
     * @param seed the serializable mapping produced by SwarmBuildContext.toSeed()
     * @return a SwarmBuildContext
     */
    public static SwarmBuildContext buildSwarmContextFromSeed(Map<String, Object> seed) {
        // TODO Risk 9: get_trajectory_span_processor + get_config not yet wired here
        log.warn("[swarm.registry] buildSwarmContextFromSeed stubbed (risk 9) — " +
                "using null config/trajectory");
        return SwarmBuildContext.fromSeed(seed, null, null);
    }
}

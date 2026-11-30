/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.swarm.providers;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * Config-sourced code and browser sub-agent providers for swarm team assembly.
 *
 * <p>Java translation of {@code jiuwenswarm/agents/swarm/providers/code_subagents.py}.
 *
 * <p>Declares the swarm-specific {@code code} and {@code browser} sub-agents as
 * {@code swarm.*} sub-agent providers resolved via {@code SubAgentSpec.factory_name}
 * during {@code spec.build()}. The explore / plan sub-agents are provided by
 * openjiuwen; {@code code_agent} and {@code browser_agent} stay swarm-side.
 *
 * <p>Risk 9: the Python module uses openjiuwen's {@code @harness_element}
 * decorator and manifest catalog APIs which do NOT exist in agent-core-java
 * yet. Provider name constants are preserved; factory functions are stubbed.
 */
public final class CodeSubagents {

    private static final Logger log = LoggerFactory.getLogger(CodeSubagents.class);

    private CodeSubagents() {
    }

    // Sub-agent provider names
    public static final String CODE_AGENT = "swarm.code_agent";
    public static final String SWARM_BROWSER_AGENT = "swarm.browser_agent";
    public static final String STATUSLINE_SETUP_AGENT = "swarm.statusline_setup_agent";

    /** Default max iterations for the code sub-agent. */
    public static final int DEFAULT_STATUSLINE_SETUP_MAX_ITERATIONS = 15;

    /** Key under ctx.extras where DeepAgentSpec.build publishes the resolved parent member model. */
    private static final String PARENT_MODEL_EXTRAS_KEY = "_parent_model";
    private static final int DEFAULT_MAX_ITERATIONS = 15;

    /**
     * Build the code sub-agent, reusing the main agent's CodingMemoryRail.
     *
     * <p>Risk 9: stubbed — build_code_agent_config + manifest not yet available.
     *
     * @param factoryKwargs provider params
     * @param ctx           the per-member build context
     * @return the spec, or null when stubbed
     */
    public static Object buildCodeAgent(Map<String, Object> factoryKwargs, Object ctx) {
        // TODO Risk 9: build_code_agent_config + @harness_element not available
        log.warn("[swarm.code_agent] buildCodeAgent stubbed (risk 9): {}", CODE_AGENT);
        return null;
    }

    /**
     * Build the status-line setup subagent for a team member.
     *
     * <p>Risk 9: stubbed.
     *
     * @param factoryKwargs provider params
     * @param ctx           the per-member build context
     * @return the spec, or null when stubbed
     */
    public static Object buildStatuslineSetupAgent(Map<String, Object> factoryKwargs, Object ctx) {
        // TODO Risk 9: build_statusline_setup_agent_config + @harness_element not available
        log.warn("[swarm.statusline_setup_agent] buildStatuslineSetupAgent stubbed (risk 9): {}", STATUSLINE_SETUP_AGENT);
        return null;
    }

    /**
     * Build the browser sub-agent config with a per-member browser_key.
     *
     * <p>Risk 9: stubbed — build_browser_agent_config + manifest not yet available.
     *
     * @param factoryKwargs provider params
     * @param ctx           the per-member build context
     * @return the spec, or null when stubbed
     */
    public static Object buildSwarmBrowserAgent(Map<String, Object> factoryKwargs, Object ctx) {
        // TODO Risk 9: build_browser_agent_config + @harness_element not available
        log.warn("[swarm.browser_agent] buildSwarmBrowserAgent stubbed (risk 9): {}", SWARM_BROWSER_AGENT);
        return null;
    }

    /**
     * Return the per-member browser_key for build_browser_agent_config.
     *
     * <p>{@code role} is only ever 'leader'/'teammate', so it collides across
     * teammates; {@code memberName} is unique per member. The session id is
     * folded in so members of different concurrent sessions that share a
     * member_name never collide onto one browser.
     *
     * @param sessionId  active session id
     * @param memberName unique member name
     * @param role       member role ('leader'/'teammate')
     * @return the browser key string (may be empty for legacy shared-browser behavior)
     */
    public static String browserKey(String sessionId, String memberName, String role) {
        String disc = (memberName != null ? memberName.trim() : "");
        if (disc.isEmpty()) {
            disc = (role != null ? role.trim() : "");
        }
        if (disc.isEmpty()) {
            return "";
        }
        return (sessionId != null && !sessionId.isEmpty()) ? sessionId + "-" + disc : disc;
    }
}

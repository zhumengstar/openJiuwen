/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import com.openjiuwen.agents.toolguardrail.ToolGuardrail;
import com.openjiuwen.agents.toolguardrail.ToolGuardrailOptions;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

/**
 * Installs the tool guardrail on DeepAgent instances before they run.
 *
 * <p>The hook this hangs off runs before every execution, so a resumed interrupt re-enters it. The
 * weak map short-circuits the repeat without touching the agent; the guardrail itself is idempotent
 * too, so a miss here is harmless rather than a second rail chain. Entries disappear when the agent
 * is collected, which matters because agents are per conversation.</p>
 *
 * <p>Installation failure propagates: a guardrail that looks installed but is not enforcing is
 * worse than a failed request.</p>
 *
 * @since 0.1.1
 */
public class GuardrailDeepAgentInstaller {
    private static final Logger LOGGER = LoggerFactory.getLogger(GuardrailDeepAgentInstaller.class);

    private final ToolGuardrailOptions options;

    private final Map<DeepAgent, Boolean> installed = Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * Creates the installer.
     *
     * @param options what to install; assembled once at startup and immutable afterwards
     * @since 0.1.1
     */
    public GuardrailDeepAgentInstaller(ToolGuardrailOptions options) {
        this.options = Objects.requireNonNull(options, "options");
    }

    /**
     * Installs the guardrail once per agent.
     *
     * @param agent agent instance to inspect; non-DeepAgent instances are skipped
     * @since 0.1.1
     */
    public void install(Object agent) {
        if (!(agent instanceof DeepAgent deepAgent)) {
            LOGGER.info("The tool guardrail supports DeepAgent only, skip agentType={}",
                    agent == null ? "null" : agent.getClass().getName());
            return;
        }
        synchronized (installed) {
            if (installed.containsKey(deepAgent)) {
                return;
            }
            ToolGuardrail.install(deepAgent, options);
            installed.put(deepAgent, Boolean.TRUE);
        }
    }
}

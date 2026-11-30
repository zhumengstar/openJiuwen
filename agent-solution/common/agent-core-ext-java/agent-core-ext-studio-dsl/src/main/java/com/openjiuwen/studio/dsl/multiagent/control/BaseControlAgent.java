/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.control;

import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.core.Message;
import com.openjiuwen.studio.dsl.multiagent.runner.StandaloneRunner;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Control agent abstraction (Python {@code agent_group/base_control_agent.py:BaseControlAgent}).
 *
 * <p>The Python base's dead {@code current_agent_calls} counter is not ported; subclasses carry
 * their own {@code current_agent_calls_count}.</p>
 *
 * @since 0.1.1
 */
public abstract class BaseControlAgent {
    /**
     * Registered agent ids eligible for selection.
     *
     * @since 0.1.1
     */
    protected final Set<String> agents;

    /**
     * Group configuration.
     *
     * @since 0.1.1
     */
    protected final AgentGroupConfig config;

    /**
     * Dispatch runtime.
     *
     * @since 0.1.1
     */
    protected final StandaloneRunner runner;

    /**
     * Whether the task reached its finish signal.
     *
     * @since 0.1.1
     */
    protected boolean taskEnd;

    /**
     * Base control agent state.
     *
     * @param agents registered agent ids
     * @param config group configuration
     * @param runner dispatch runtime
     * @since 0.1.1
     */
    protected BaseControlAgent(Set<String> agents, AgentGroupConfig config, StandaloneRunner runner) {
        this.agents = agents;
        this.config = config;
        this.runner = runner;
    }

    /**
     * Python {@code execute} parity — the control call loop as a message iterator (generator
     * semantics).
     *
     * @param inputs user input or message payload
     * @param session session, may be null (rides inside the dispatch map)
     * @param kwargs extra loop kwargs ({@code reset_count}, {@code runtime_context}, ...)
     * @return control-flow message iterator
     * @since 0.1.1
     */
    public abstract Iterator<Message> execute(Object inputs, AgentGroupSession session, Map<String, Object> kwargs);

    /**
     * Python {@code select_agent} parity — selection priority adjudication (handoff > interrupt
     * LIFO > main agent).
     *
     * @param inputs current dispatch inputs
     * @return next agent id, null when none available
     * @since 0.1.1
     */
    public abstract String selectAgent(Map<String, Object> inputs);

    /**
     * isTaskEnd.
     *
     * @return true once a FINISH signal was classified
     * @since 0.1.1
     */
    public boolean isTaskEnd() {
        return taskEnd;
    }
}

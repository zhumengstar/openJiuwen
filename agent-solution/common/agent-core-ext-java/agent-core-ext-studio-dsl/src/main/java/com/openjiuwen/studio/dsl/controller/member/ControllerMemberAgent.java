/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.member;

import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.studio.dsl.controller.ControllerAgent;
import com.openjiuwen.studio.dsl.controller.state.AgentState;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Member adapter for the controller agent (FEAT-031 §5) — wraps the single-agent execution
 * engine ({@link ControllerAgent}) behind the multi-agent runtime's {@link MemberAgent} surface,
 * so a {@code HierarchicalAgentGroup} member runs the Python {@code jiuwen.controller.Agent}
 * semantics.
 *
 * <p>Boundary (FEAT-031 §5 / L2 §1.1): this adapter only forwards dispatch messages and
 * round-trips member state; IR loading / assembly / node execution stay out of this slice
 * (host-injected {@code ControllerWorkflowExecutor}).</p>
 *
 * <p>{@code astream} extracts {@code inputs} (user input) and the {@code runtime_context} from
 * the dispatch map and forwards them to {@link ControllerAgent#astream}; {@code getState} returns
 * the {@link AgentState#toDict()} snake_case map (a plain {@code Map} the
 * {@code RunState.membersState} serializer passes through), {@code loadState} rebuilds the agent
 * from the same map ({@code AgentState.fromDict}).</p>
 *
 * @since 0.1.1
 */
public final class ControllerMemberAgent implements MemberAgent {
    private final ControllerAgent agent;

    /**
     * Wrap an existing controller agent.
     *
     * @param agent controller agent (never null)
     * @since 0.1.1
     */
    public ControllerMemberAgent(ControllerAgent agent) {
        this.agent = agent;
    }

    @Override
    public Iterator<Object> astream(Map<String, Object> message, AgentGroupSession session) {
        Map<String, Object> kwargs = new LinkedHashMap<>();
        if (message != null) {
            for (Map.Entry<String, Object> entry : message.entrySet()) {
                if ("inputs".equals(entry.getKey())) {
                    continue;
                }
                if (entry.getValue() != null) {
                    kwargs.put(entry.getKey(), entry.getValue());
                }
            }
        }
        if (session != null) {
            kwargs.putIfAbsent("session", session);
        }
        Object inputs = message == null ? null : message.get("inputs");
        return agent.astream(inputs, kwargs);
    }

    @Override
    public Object getState() {
        AgentState state = agent.getState();
        return state == null ? null : state.toDict();
    }

    @Override
    @SuppressWarnings("unchecked")
    public void loadState(Object state) {
        if (state instanceof Map<?, ?> map) {
            agent.loadState(AgentState.fromDict((Map<String, Object>) map));
        }
    }

    /**
     * The wrapped controller agent.
     *
     * @return controller agent
     * @since 0.1.1
     */
    public ControllerAgent getAgent() {
        return agent;
    }
}

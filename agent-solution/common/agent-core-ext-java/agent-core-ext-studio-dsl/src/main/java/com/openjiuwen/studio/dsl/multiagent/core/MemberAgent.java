/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.core;

import com.openjiuwen.core.session.AgentGroupSession;

import java.util.Iterator;
import java.util.Map;

/**
 * Agent-like surface a {@link Member} drives, mirroring the Python oracle's underlying
 * {@code jiuwen.controller.agent.agent.Agent}: {@code astream(**message)}, {@code get_state()},
 * {@code load_state(state)}.
 *
 * <p>The underlying agent is provided by the host / §3 node executors (node execution semantics
 * are OUT of this slice); the runtime only consumes this interface. {@code message} carries the
 * full dispatch kwargs map ({@code inputs}, {@code runtime_context}, {@code handoff_context},
 * {@code session}, ...), mirroring Python's {@code astream(**message)} explosion.</p>
 *
 * @since 0.1.1
 */
public interface MemberAgent {
    /**
     * Python {@code Agent.astream(**message)} parity — stream chunks for one dispatch.
     *
     * <p>Chunks classified as control-flow signals must be {@link StreamData} frames carrying
     * {@link StreamCode#CONTROLLER_AGENT_HANDOFF_MESSAGE}, {@link StreamCode#CONTROLLER_AGENT_INTERRUPT_MESSAGE}
     * or {@link StreamCode#ERROR}; every other chunk is treated as a regular {@code STREAM} frame.</p>
     *
     * @param message dispatch kwargs map (never null)
     * @param session session extracted from {@code message.get("session")} when present, else
     *                null
     * @return lazy chunk iterator
     * @since 0.1.1
     */
    Iterator<Object> astream(Map<String, Object> message, AgentGroupSession session);

    /**
     * Python {@code Agent.get_state()} parity — used by {@code RunState.membersState} snapshots.
     *
     * @return opaque agent state
     * @since 0.1.1
     */
    Object getState();

    /**
     * Python {@code Agent.load_state(state)} parity — used when restoring member instances.
     *
     * @param state previously saved agent state
     * @since 0.1.1
     */
    void loadState(Object state);
}

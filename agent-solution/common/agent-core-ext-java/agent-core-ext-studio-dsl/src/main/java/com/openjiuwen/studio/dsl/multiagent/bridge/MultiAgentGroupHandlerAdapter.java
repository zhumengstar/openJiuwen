/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.bridge;

import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.studio.dsl.multiagent.HierarchicalAgentGroup;

import java.util.Map;
import java.io.Closeable;
import java.io.IOException;
import java.util.Iterator;
import java.util.Optional;

/**
 * FEAT-002 access bridge (L2 §4.10): presents the {@link HierarchicalAgentGroup} as an
 * agent-like object ({@code invoke}/{@code stream}) that a host wraps with
 * {@code JiuwenCoreAgentHandler} (located in
 * {@code agent-runtime-java/service/agent-service-adapters/agent-service-adapters-agentcore} —
 * the runtime stays unaware a multi-agent group exists, L2 D12).
 *
 * <p>The runtime (RunnerImpl) reflects on {@link AgentSessionApi} (the superclass of
 * {@link AgentGroupSession}), so the bridge surface must be declared with the superclass
 * type (L2 §4.10 contract); the group-internal {@link AgentGroupSession} overloads remain
 * for hosts holding a real group session. Sessions are passed through unchanged when they
 * already are group sessions; plain runtime sessions are adapted by copying conversation id +
 * state so members (which require {@code AgentGroupSession}) stay satisfied.</p>
 *
 * <p>This adapter deliberately carries no dependency on the runtime module: the host performs the
 * {@code new JiuwenCoreAgentHandler(adapter)} wiring itself.</p>
 *
 * @since 0.1.1
 */
public class MultiAgentGroupHandlerAdapter {
    private HierarchicalAgentGroup group;

    /**
     * Adapter over a started group.
     *
     * @param group the multi-agent group to expose
     * @since 0.1.1
     */
    public MultiAgentGroupHandlerAdapter(HierarchicalAgentGroup group) {
        this.group = group;
    }

    /**
     * Subclass hook for adapters that manage the group lifecycle themselves (e.g.
     * {@link ResumingGroupHandlerAdapter}); {@link #getGroup()} returns null until the subclass
     * supplies a group.
     *
     * @since 0.1.1
     */
    protected MultiAgentGroupHandlerAdapter() {
    }

    /**
     * Agent-like invoke for the serve runtime (L2 §4.10) — drains the group stream and returns
     * the last data frame (Python agent-like {@code invoke} parity for
     * {@code JiuwenCoreAgentHandler#runAgent}).
     *
     * @param inputs user input or message payload
     * @param session runtime session (plain {@code AgentSessionApi} at the FEAT-002 boundary)
     * @return last stream data frame, null when the group produced nothing
     * @since 0.1.1
     */
    public Object invoke(Object inputs, AgentSessionApi session) {
        return invoke(inputs, adapt(session).orElse(null));
    }

    /**
     * Agent-like stream for the serve runtime (L2 §4.10) — the group stream data frame iterator
     * (Python agent-like {@code stream} parity for {@code JiuwenCoreAgentHandler#runAgentStreaming}).
     *
     * @param inputs user input or message payload
     * @param session runtime session (plain {@code AgentSessionApi} at the FEAT-002 boundary)
     * @return stream data frame iterator
     * @since 0.1.1
     */
    public Iterator<Object> stream(Object inputs, AgentSessionApi session) {
        return stream(inputs, adapt(session).orElse(null));
    }

    /**
     * Agent-like invoke — drains the group stream and returns the last data frame.
     *
     * @param inputs user input or message payload
     * @param session group session, may be null
     * @return last stream data frame, null when the group produced nothing
     * @since 0.1.1
     */
    public Object invoke(Object inputs, AgentGroupSession session) {
        Object last = null;
        Iterator<Object> frames = group.astream(inputs, session);
        try {
            while (frames.hasNext()) {
                last = frames.next();
            }
        } finally {
            closeQuietly(frames);
        }
        return last;
    }

    /**
     * Agent-like stream — the group stream data frame iterator.
     *
     * @param inputs user input or message payload
     * @param session group session, may be null
     * @return stream data frame iterator
     * @since 0.1.1
     */
    public Iterator<Object> stream(Object inputs, AgentGroupSession session) {
        return group.astream(inputs, session);
    }

    /**
     * group.
     *
     * @return the wrapped group
     * @since 0.1.1
     */
    public HierarchicalAgentGroup getGroup() {
        return group;
    }

    /**
     * Adapts a runtime session to a group session: group sessions pass through unchanged, null
     * yields empty, plain runtime sessions are copied (conversation id + state) into a group
     * session so members (which require {@code AgentGroupSession}) stay satisfied.
     *
     * @param session runtime session, may be null
     * @return adapted group session or empty when the input is null
     * @since 0.1.1
     */
    protected static Optional<AgentGroupSession> adapt(AgentSessionApi session) {
        if (session instanceof AgentGroupSession groupSession) {
            return Optional.of(groupSession);
        }
        if (session == null) {
            return Optional.empty();
        }
        // conversation identity + state preserved; the group stream (not session.writeStream)
        // is the output channel, so the adapted session loses the runtime writeStream routing
        Map<String, Object> state = session instanceof com.openjiuwen.core.session.AgentSession agentSession
                ? agentSession.dumpState() : Map.of();
        return Optional.of(new AgentGroupSession(session.getSessionId(), state));
    }

    /**
     * Best-effort cleanup of a stream iterator: closes it when it implements
     * {@link Closeable}, swallowing close failures (the group's finally parity already
     * stopped the group).
     *
     * @param iterator stream iterator, may be null
     * @since 0.1.1
     */
    protected static void closeQuietly(Iterator<?> iterator) {
        if (iterator instanceof Closeable closeable) {
            try {
                closeable.close();
            } catch (IOException | RuntimeException e) {
                // best-effort cleanup: the group's finally parity already stopped the group
            }
        }
    }
}

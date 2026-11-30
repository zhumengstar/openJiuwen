/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.support;

import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Scripted {@link MemberAgent} test double: replays a chunk list per astream call and records
 * every received dispatch map.
 *
 * @since 0.1.1
 */
public final class ScriptedAgent implements MemberAgent {
    private final List<List<Object>> scripts = new ArrayList<>();
    private final List<Map<String, Object>> received = new ArrayList<>();
    private final List<AgentGroupSession> receivedSessions = new ArrayList<>();
    private int callIndex;
    private Object state;
    private RuntimeException failure;

    /**
     * Appends one call's chunk script.
     *
     * @param chunks chunks to replay for the next call
     * @return this agent
     * @since 0.1.1
     */
    public ScriptedAgent then(List<Object> chunks) {
        scripts.add(new ArrayList<>(chunks));
        return this;
    }

    /**
     * Makes every subsequent astream call fail (simulates a broken member).
     *
     * @param failure exception to throw
     * @return this agent
     * @since 0.1.1
     */
    public ScriptedAgent failingWith(RuntimeException failure) {
        this.failure = failure;
        return this;
    }

    @Override
    public Iterator<Object> astream(Map<String, Object> message, AgentGroupSession session) {
        received.add(message == null ? new LinkedHashMap<>() : new LinkedHashMap<>(message));
        receivedSessions.add(session);
        if (failure != null) {
            throw new IllegalStateException("Scripted failure: " + failure.getMessage(), failure);
        }
        List<Object> script = callIndex < scripts.size() ? scripts.get(callIndex) : List.of();
        callIndex++;
        return List.copyOf(script).iterator();
    }

    @Override
    public Object getState() {
        return state;
    }

    @Override
    public void loadState(Object restored) {
        this.state = restored;
    }

    /**
     * received.
     *
     * @return dispatch maps recorded so far
     * @since 0.1.1
     */
    public List<Map<String, Object>> getReceived() {
        return received;
    }

    /**
     * receivedSessions.
     *
     * @return sessions recorded so far
     * @since 0.1.1
     */
    public List<AgentGroupSession> getReceivedSessions() {
        return receivedSessions;
    }

    /**
     * calls.
     *
     * @return number of astream invocations
     * @since 0.1.1
     */
    public int getCalls() {
        return received.size();
    }
}

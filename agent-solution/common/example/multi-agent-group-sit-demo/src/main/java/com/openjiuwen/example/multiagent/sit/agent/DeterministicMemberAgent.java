/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multiagent.sit.agent;

import com.openjiuwen.core.session.AgentGroupSessionApi;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Deterministic member for the SIT group fixture.
 *
 * @since 0.1.1
 */
public final class DeterministicMemberAgent implements MemberAgent {
    private static final String PHASE = "phase";
    private static final String AWAITING_INPUT = "awaiting-input";
    private static final String PRE_INTERRUPT_ACTIONS = "pre_interrupt_actions";
    private static final String RESUME_ACTIONS = "resume_actions";

    private final String agentId;
    private final Map<String, Object> state = new LinkedHashMap<>();

    /**
     * Creates a deterministic member.
     *
     * @param agentId stable member id
     */
    public DeterministicMemberAgent(String agentId) {
        this.agentId = agentId;
    }

    @Override
    public Iterator<Object> astream(Map<String, Object> message, AgentGroupSessionApi session) {
        String query = query(message);
        List<Object> frames = new ArrayList<>();
        if ("go-b".equals(query) && "main".equals(agentId)) {
            frames.add(handoff("sub-a"));
            return frames.iterator();
        }
        if ("go-b".equals(query) && "sub-a".equals(agentId)) {
            frames.add(handoff("sub-b"));
            return frames.iterator();
        }
        if ("go-ghost".equals(query)) {
            frames.add(handoff("ghost"));
            return frames.iterator();
        }
        if ("ask-user".equals(query) && "main".equals(agentId)) {
            frames.add(handoff("sub-a"));
            return frames.iterator();
        }
        if ("ask-user".equals(query)) {
            state.put(PHASE, AWAITING_INPUT);
            state.put(PRE_INTERRUPT_ACTIONS, count(PRE_INTERRUPT_ACTIONS) + 1);
            frames.add(new StreamData(StreamCode.CONTROLLER_AGENT_INTERRUPT_MESSAGE.getValue(),
                    "interrupt", Map.of("agent_id", agentId, "prompt", "input-required",
                            PRE_INTERRUPT_ACTIONS, count(PRE_INTERRUPT_ACTIONS)), ""));
            return frames.iterator();
        }
        boolean resumed = AWAITING_INPUT.equals(state.get(PHASE));
        if (resumed) {
            state.put(PHASE, "resumed");
            state.put(RESUME_ACTIONS, count(RESUME_ACTIONS) + 1);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("agent_id", agentId);
        data.put("echo", query);
        data.put(PHASE, resumed ? "resumed" : "fresh");
        data.put(PRE_INTERRUPT_ACTIONS, count(PRE_INTERRUPT_ACTIONS));
        data.put(RESUME_ACTIONS, count(RESUME_ACTIONS));
        data.put("conversation_id", session == null ? "" : String.valueOf(session.getSessionId()));
        frames.add(new StreamData(StreamCode.CONTROLLER_INTERMEDIATE_MESSAGE.getValue(), "stream", data, ""));
        frames.add(new StreamData(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue(), "finish", Map.of(), ""));
        return frames.iterator();
    }

    @Override
    public Object getState() {
        return new LinkedHashMap<>(state);
    }

    @Override
    public void loadState(Object restored) {
        state.clear();
        if (restored instanceof Map<?, ?> map) {
            map.forEach((k, v) -> state.put(String.valueOf(k), v));
        }
    }

    private static String query(Map<String, Object> message) {
        if (message == null) {
            return "";
        }
        Object inputs = message.get("inputs");
        if (inputs instanceof Map<?, ?> map && map.get("query") != null) {
            return String.valueOf(map.get("query"));
        }
        return String.valueOf(message.getOrDefault("query", ""));
    }

    private StreamData handoff(String target) {
        Map<String, Object> targetAgent = new LinkedHashMap<>();
        targetAgent.put("id", target);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("target_agent", targetAgent);
        payload.put("from_agent", agentId);
        return new StreamData(StreamCode.CONTROLLER_AGENT_HANDOFF_MESSAGE.getValue(),
                "handoff", payload, "");
    }

    private int count(String key) {
        Object value = state.get(key);
        return value instanceof Number number ? number.intValue() : 0;
    }
}

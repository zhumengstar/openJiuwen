/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.multiagent;

import com.openjiuwen.studio.dsl.multiagent.bridge.GroupStateStore;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory {@link GroupStateStore} keyed by conversation id.
 *
 * <p>The multi-agent group stops itself once a request's stream is drained; a paused run
 * (interrupt) must be restarted from its saved state on the next request. The store keeps that
 * state per conversation so the {@code ResumingGroupHandlerAdapter} can restore it. A production
 * deployment would persist {@code AgentGroupState.toDict()} instead (FEAT-003), which is out of
 * this demo's scope.</p>
 *
 * @since 0.1.1
 */
@Component
public class InMemoryGroupStateStore implements GroupStateStore {
    private final Map<String, AgentGroupState> states = new ConcurrentHashMap<>();

    @Override
    public void save(String conversationId, AgentGroupState state) {
        if (conversationId != null) {
            states.put(conversationId, state);
        }
    }

    @Override
    public AgentGroupState take(String conversationId) {
        return conversationId == null ? null : states.remove(conversationId);
    }

    @Override
    public void remove(String conversationId) {
        if (conversationId != null) {
            states.remove(conversationId);
        }
    }
}

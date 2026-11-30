/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multiagent.sit.service;

import com.openjiuwen.studio.dsl.multiagent.bridge.GroupStateStore;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory conversation-scoped group state store for the SIT fixture.
 *
 * @since 0.1.1
 */
public final class InMemoryGroupStateStore implements GroupStateStore {
    private final Map<String, AgentGroupState> states = new ConcurrentHashMap<>();

    @Override
    public void save(String conversationId, AgentGroupState state) {
        if (conversationId != null && state != null) {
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

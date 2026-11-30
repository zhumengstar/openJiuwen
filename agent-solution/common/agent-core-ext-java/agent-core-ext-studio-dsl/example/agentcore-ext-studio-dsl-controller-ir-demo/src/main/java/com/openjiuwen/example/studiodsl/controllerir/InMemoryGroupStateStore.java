/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.controllerir;

import com.openjiuwen.studio.dsl.multiagent.bridge.GroupStateStore;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * conversationId → {@link AgentGroupState} 内存存储（生产可改为持久化 {@code toDict()}，FEAT-003）。
 *
 * @since 0.1.1
 */
@Component
public class InMemoryGroupStateStore implements GroupStateStore {
    private static final Logger LOG = LoggerFactory.getLogger(InMemoryGroupStateStore.class);

    private final Map<String, AgentGroupState> states = new ConcurrentHashMap<>();

    @Override
    public void save(String conversationId, AgentGroupState state) {
        if (conversationId != null) {
            states.put(conversationId, state);
            LOG.info("group state saved: conversationId={}, interruptedAgents={}, members={}",
                    conversationId, state.getInterruptedAgents(), state.getRunState().getMembersState().keySet());
        }
    }

    @Override
    public AgentGroupState take(String conversationId) {
        AgentGroupState state = conversationId == null ? null : states.remove(conversationId);
        LOG.info("group state take: conversationId={}, present={}", conversationId, state != null);
        return state;
    }

    @Override
    public void remove(String conversationId) {
        if (conversationId != null) {
            states.remove(conversationId);
        }
    }
}

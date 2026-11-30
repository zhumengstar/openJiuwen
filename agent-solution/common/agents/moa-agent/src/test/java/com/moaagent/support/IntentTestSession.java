/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.support;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 提供意图路由测试所需的内存会话状态和事件记录。
 *
 * @since 0.1.0
 */
public final class IntentTestSession implements TestSession {
    private final String sessionId;
    private final Map<String, Object> state;

    public IntentTestSession(String sessionId) {
        this(sessionId, new ConcurrentHashMap<>());
    }

    public IntentTestSession(String sessionId, Map<String, Object> state) {
        this.sessionId = sessionId;
        this.state = state;
    }

    @Override
    public String getSessionId() {
        return sessionId;
    }

    @Override
    public Object getState(String key) {
        return state.get(key);
    }

    @Override
    public void updateState(Map<String, Object> values) {
        state.putAll(values);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.support;

import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.StreamEmitter;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.session.stream.StreamWriterManager;
import com.openjiuwen.harness.deep_agent.DeepAgentSession;

import java.util.List;
import java.util.Map;

/**
 * Configures MOA session streams and request-local bindings through native session APIs.
 *
 * @since 0.1.0
 */
public final class AgentSessions {
    private AgentSessions() { }

    /**
     * 通过会话接口读取当前环境，不维护额外环境副本。
     *
     * @param session 会话
     * @param key 环境键
     * @return 环境值
     */
    public static Object env(AgentSessionApi session, String key) {
        return session.getEnvs().get(key);
    }

    /**
     * 将请求级对象绑定到支持环境写入的原生会话。
     *
     * @param session 会话
     * @param key 环境键
     * @param value 环境值
     * @throws IllegalArgumentException 会话没有受支持的环境写入入口
     */
    public static void bind(AgentSessionApi session, String key, Object value) {
        if (session instanceof AgentSession facade) {
            facade.getInner().config().setEnvs(Map.of(key, value));
            return;
        }
        if (session instanceof DeepAgentSession deep) {
            deep.setEnvs(Map.of(key, value));
            return;
        }
        throw new IllegalArgumentException("Session does not support request environment binding");
    }

    /**
     * 创建使用 OUTPUT 流模式的会话。
     *
     * @param id 会话标识
     * @param envs 会话环境
     * @param card 智能体卡片
     * @return 新会话
     */
    public static AgentSession create(String id, Map<String, Object> envs, Object card) {
        return create(id, envs, card, List.of(StreamMode.OUTPUT));
    }

    /**
     * 创建指定流模式的会话。
     *
     * @param id 会话标识
     * @param envs 会话环境
     * @param card 智能体卡片
     * @param modes 流模式
     * @return 新会话
     */
    public static AgentSession create(String id, Map<String, Object> envs, Object card, List<StreamMode> modes) {
        return new AgentSession(id, envs, card,
                new StreamWriterManager(new StreamEmitter(), modes), true, Map.of());
    }
}

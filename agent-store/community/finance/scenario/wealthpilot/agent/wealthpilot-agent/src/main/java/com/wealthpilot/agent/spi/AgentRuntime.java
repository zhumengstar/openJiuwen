/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.spi;

import com.wealthpilot.agent.model.AgentEvent;
import com.wealthpilot.agent.model.ChatCommand;
import reactor.core.publisher.Flux;

/**
 * Agent 运行时 SPI（移植 Python backend/app/agent/runtime.py 的 AgentRuntime 职责）。
 *
 * <p>与旧单方法 SPI 的区别：新增热更新与缓存管理方法，对齐 Python runtime 的
 * reload_model / reload_mcps / drop_all_agents / drop_agent / warm_up。实现见
 * {@code runtime.deep.DeepAgentRuntime}。</p>
 *
 * @since 0.1.0
 */
public interface AgentRuntime {
    /**
     * 一轮对话：返回 AgentEvent 流（text/reasoning/tool_call/final/error/interrupt）。
     * 冷流，订阅时才建 agent 并泵送；{@code done} 帧由 api 层（Phase 3b）在 onComplete 后追加。
     */
    Flux<AgentEvent> chat(ChatCommand cmd);

    /**
     * 应用启动时预注册 MCP 连接（对齐 Python lifespan warm_up）。
     */
    void warmUp();

    /**
     * 管理页改模型后：重建 Model 快照 + 清空 agent 缓存（对齐 Python reload_model）。
     */
    void reloadModel();

    /**
     * 管理页改 MCP 后：重注册连接 + 清空 agent 缓存（对齐 Python reload_mcps）。
     */
    void reloadMcps();

    /**
     * 清空 per-session agent 缓存（技能/模型/MCP 变更后，下次建 agent 读最新值）。
     */
    void dropAllAgents();

    /**
     * 会话删除时移除其缓存的 agent（对齐 Python drop_agent）。
     */
    void dropAgent(String sessionId);
}

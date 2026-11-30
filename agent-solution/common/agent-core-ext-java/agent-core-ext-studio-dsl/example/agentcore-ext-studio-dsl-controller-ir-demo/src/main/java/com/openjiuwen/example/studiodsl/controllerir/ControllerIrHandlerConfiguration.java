/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.controllerir;

import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.studio.dsl.config.StudioDslRedisAccess;
import com.openjiuwen.studio.dsl.conversation.ConversationHistoryStore;
import com.openjiuwen.studio.dsl.conversation.RedisConversationHistoryStore;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrAssembleResult;
import com.openjiuwen.studio.dsl.multiagent.bridge.GroupStateStore;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the IR-assembled multi-agent group into the java-runtime：启动时装配 bundle
 * （无 {@code LLM_API_KEY} 时 {@code ControllerIrGroupFactory.requireLlm()} 直接抛错并给出指引），
 * 组通过 {@link IrResumingAdapter} 呈现给 {@code JiuwenCoreAgentHandler}；每次请求重建组实例
 * （防状态泄漏，与 multiagent-demo 同策略），请求前注入合并模型映射。
 *
 * <p>Redis 统一装配在 {@link ControllerIrRedisConfiguration}（handler 经参数依赖
 * installer bean，保证 install 先于本类的 bundle 装配）。</p>
 *
 * @since 0.1.1
 */
@Configuration
public class ControllerIrHandlerConfiguration {
    /**
     * The single {@link AgentHandler} bean consumed by the runtime orchestrator.
     *
     * @param store conversation-scoped group state store
     * @param redisInstaller 统一 Redis 安装标记（仅用于装配顺序：install 先于 bundle 装配）
     * @return the runtime handler over the resuming bridge
     * @since 0.1.1
     */
    @Bean
    public AgentHandler controllerIrHandler(GroupStateStore store,
            ControllerIrRedisConfiguration.ControllerIrRedisInstaller redisInstaller) {
        DemoSandboxSupport.initialize();
        ControllerIrAssembleResult result = ControllerIrGroupFactory.assemble();
        IrModelMapping merged = ControllerIrGroupFactory.hostModelMapping();
        // 会话历史（Python agentBuilder:conversation 等价物）：请求前按 conversationId 注入，
        // 本轮结束把控制器聚合历史写回 —— 多轮/中断恢复的 LLM prompt 与平台一致。
        ConversationHistoryStore historyStore =
                new RedisConversationHistoryStore(StudioDslRedisAccess.requireRedisClient());
        // IrAgentHandler：core 0.1.17 Runner 流式路径不再反射 duck-typed POJO，handler 层恢复
        return new IrAgentHandler(new IrResumingAdapter(
                session -> ControllerIrGroupFactory.newGroup(result, merged, session), store, merged, historyStore));
    }
}

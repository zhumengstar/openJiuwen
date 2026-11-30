/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.multiagent;

import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.studio.dsl.multiagent.bridge.GroupStateStore;
import com.openjiuwen.studio.dsl.multiagent.bridge.ResumingGroupHandlerAdapter;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the multi-agent group into the java-runtime.
 *
 * <p>The FEAT-002 bridge ({@code MultiAgentGroupHandlerAdapter}) is presented as the agent
 * wrapped by {@code JiuwenCoreAgentHandler}; the runtime's {@code RunnerImpl} reflects on
 * {@code invoke/stream(Object, AgentSessionApi)} and stays unaware a group exists. The
 * {@link ResumingGroupHandlerAdapter} adds the piece the plain bridge lacks for a server host:
 * the group stops itself once a request's stream is drained, so every request must restart it
 * — either fresh, or from the paused state saved under the conversation id (see
 * {@link InMemoryGroupStateStore}).</p>
 *
 * @since 0.1.1
 */
@Configuration
public class MultiAgentHandlerConfiguration {
    /**
     * The single {@link AgentHandler} bean consumed by the runtime orchestrator.
     *
     * @param store conversation-scoped group state store
     * @return the runtime handler over the resuming bridge
     * @since 0.1.1
     */
    @Bean
    public AgentHandler multiAgentHandler(GroupStateStore store) {
        // TravelAgentHandler：core 0.1.17 Runner 流式路径不再反射 duck-typed POJO，handler 层恢复
        return new TravelAgentHandler(
                new ResumingGroupHandlerAdapter(TravelAssistantGroupFactory::newGroup, store));
    }
}

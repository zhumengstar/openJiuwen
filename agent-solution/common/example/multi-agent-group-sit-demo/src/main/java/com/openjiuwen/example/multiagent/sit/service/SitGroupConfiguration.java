/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multiagent.sit.service;

import com.openjiuwen.example.multiagent.sit.agent.MultiAgentGroupDefinition;
import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;
import com.openjiuwen.studio.dsl.multiagent.bridge.GroupStateStore;
import com.openjiuwen.studio.dsl.multiagent.bridge.ResumingGroupHandlerAdapter;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * Spring wiring for the deterministic multi-agent SIT group.
 *
 * @since 0.1.1
 */
@Configuration(proxyBeanMethods = false)
public class SitGroupConfiguration {
    /**
     * Conversation-scoped group state stored beside the runtime's A2A Task snapshots.
     *
     * @param redisClient shared runtime Redis client
     * @param middlewareProperties runtime middleware settings
     * @return persistent group state store
     */
    @Bean
    @Profile("ma08")
    GroupStateStore sitGroupStateStore(RuntimeRedisClient redisClient, MiddlewareProperties middlewareProperties) {
        return new RedisGroupStateStore(redisClient,
                middlewareProperties.getCheckpointer().getTtlSeconds());
    }

    /**
     * Keeps the existing fixture scenarios independent of Redis.
     *
     * @return process-local group state store
     */
    @Bean
    @Profile("!ma08")
    GroupStateStore inMemoryGroupStateStore() {
        return new InMemoryGroupStateStore();
    }

    /**
     * Standard AgentHandler Bean for the multi-agent group.
     *
     * @param store conversation-scoped group state store
     * @return agent handler
     */
    @Bean
    AgentHandler sitGroupHandler(GroupStateStore store) {
        ResumingGroupHandlerAdapter adapter =
                new ResumingGroupHandlerAdapter(MultiAgentGroupDefinition::create, store);
        return new JiuwenCoreAgentHandler(adapter);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.sit.service;

import com.openjiuwen.service.spec.spi.RuntimeRedisClient;
import com.openjiuwen.studio.dsl.config.StudioDslRedisAccess;
import com.openjiuwen.studio.dsl.store.ConversationValsStores;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Spring wiring for the Studio IR runtime fixture.
 *
 * @since 2026-09-28
 */
@Configuration(proxyBeanMethods = false)
public class SitWorkflowAgentConfiguration {
    /**
     * Loads the fixture IR and exposes it through a standard AgentHandler.
     *
     * @param redisClientProvider optional runtime Redis client provider used by the Studio DSL nodes
     * @return agent handler
     * @throws IOException when the fixture IR cannot be read
     */
    @Bean
    SwitchableStudioAgentHandler studioDslIrSitHandler(
            ObjectProvider<RuntimeRedisClient> redisClientProvider) throws IOException {
        RuntimeRedisClient redisClient = redisClientProvider.getIfAvailable();
        if (redisClient != null) {
            StudioDslRedisAccess.install(redisClient);
        } else {
            // No runtime Redis in the local SIT profile: fall back to the in-memory
            // conversation store so a standalone fixture run needs no middleware.
            ConversationValsStores.setDefault(ConversationValsStores.memoryStore());
        }
        ClassPathResource resource = new ClassPathResource("ir/sit-no-llm.json");
        String json;
        try (var in = resource.getInputStream()) {
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        return new SwitchableStudioAgentHandler(json);
    }
}

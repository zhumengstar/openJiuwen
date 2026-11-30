/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.a2a;

import com.openjiuwen.core.common.concurrent.OpenJiuwenExecutors;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;
import com.openjiuwen.studio.dsl.config.StudioDslRedisAccess;
import com.openjiuwen.studio.dsl.store.ConversationValsStores;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;

import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Studio IR balance-inquiry runtime hosted by {@code agent-service-app} (A2A HTTP).
 *
 * <p>Path: {@code StudioIrSdk} → {@link WorkflowAgent} → {@link JiuwenCoreAgentHandler}
 * → Spring Boot A2A endpoints (AgentADeepAgentApplication / BalanceAgentApplication pattern).
 *
 * <p>When {@code DEMO_SMOKE=true}, smoke runs in {@link StudioDslSmokeRunner} during
 * ApplicationReady; this {@code main} then stops the Handler, shuts down managed executors
 * (including non-daemon {@code workflow-stream} workers), and exits the Spring context
 * after {@code SpringApplication.run} returns — avoiding close-during-event-dispatch.
 *
 * @since 0.1.1
 */
@SpringBootApplication
@EnableConfigurationProperties(StudioDslDemoProperties.class)
public class StudioDslIrA2aBridgeApplication {
    private static final Logger LOG =
            Logger.getLogger(StudioDslIrA2aBridgeApplication.class.getName());

    /**
     * Boots the Spring A2A host; finishes smoke shutdown after run returns when enabled.
     *
     * @param args unused Spring Boot args
     */
    public static void main(String[] args) {
        ConfigurableApplicationContext ctx =
                SpringApplication.run(StudioDslIrA2aBridgeApplication.class, args);
        finishSmokeIfRequested(ctx);
    }

    /**
     * After event dispatch completes, stop Handler + executors and close the context.
     *
     * @param ctx started Spring context
     */
    private static void finishSmokeIfRequested(ConfigurableApplicationContext ctx) {
        StudioDslDemoProperties props = ctx.getBean(StudioDslDemoProperties.class);
        if (!props.isSmokeOnStartup()) {
            return;
        }
        LOG.log(Level.INFO, "smoke finished; shutting down Handler and managed executors");
        ctx.getBean(AgentHandler.class).stop();
        // workflow-stream pools are non-daemon; without this the JVM stays alive.
        OpenJiuwenExecutors.shutdownAll();
        SpringApplication.exit(ctx, () -> 0);
    }

    /**
     * Registers the FEAT-002 Handler bean consumed by agent-service-app orchestrator.
     *
     * @param demoProperties nested LLM + smoke settings
     * @param redisClientProvider optional runtime Redis client provider used by the Studio DSL nodes
     * @return agentcore Handler wrapping assembled Studio IR workflow
     * @throws IOException if IR resource cannot be read
     */
    @Bean
    AgentHandler studioDslBalanceAgentHandler(
            StudioDslDemoProperties demoProperties,
            ObjectProvider<RuntimeRedisClient> redisClientProvider)
            throws IOException {
        RuntimeRedisClient redisClient = redisClientProvider.getIfAvailable();
        if (redisClient != null) {
            StudioDslRedisAccess.install(redisClient);
        } else {
            // No runtime Redis in this standalone demo (README: no Redis): fall back to
            // the in-memory conversation store required explicitly since 825c5e42a.
            ConversationValsStores.setDefault(ConversationValsStores.memoryStore());
        }
        StudioDslLlmProperties llm = demoProperties.getLlm();
        StudioIrBalanceAgentFactory.Assembled assembled = StudioIrBalanceAgentFactory.create(llm);
        return new StudioDslModelMappingHandler(
                assembled.agent(), assembled.modelMapping(), assembled.crossCutting());
    }
}

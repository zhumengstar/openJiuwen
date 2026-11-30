/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.config;

import com.openjiuwen.core.foundation.llm.Model.ModelClientFactory;
import com.openjiuwen.swarm.common.ModelConfiguration;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.plugin.host.DefaultModelService;
import com.openjiuwen.swarm.plugin.host.ModelServiceRegistry;
import com.openjiuwen.swarm.plugin.host.PluginHost;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.function.Supplier;

/**
 * Cordis plugin host lifecycle wiring for the agent server.
 *
 * <p>The host starts as early as possible (Spring {@code PostConstruct}
 * runs after dependency injection and before any service handlers
 * register) and stops on {@code PreDestroy} so plugin classloaders
 * are released before the JVM exits.
 *
 * <p>The host installs the historical {@code JiuwenSwarmOpenAI}
 * factory as the legacy fallback; when a Cordis slot is also present
 * the {@link DefaultModelService} prefers the slot (plan §4.5).
 */
@Configuration
public class PluginHostConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(PluginHostConfiguration.class);

    @Bean
    PluginHostLifecycle pluginHostLifecycle(
            ObjectProvider<ModelClientFactory> legacyFactoryProvider) {
        return new PluginHostLifecycle(legacyFactoryProvider);
    }

    /**
     * Spring-friendly adapter around {@link PluginHost}. Implements
     * {@code InitializingBean} (via {@code @PostConstruct}) and
     * {@code DisposableBean} (via {@code @PreDestroy}) without forcing
     * a hard dependency on the Spring lifecycle interfaces.
     */
    public static final class PluginHostLifecycle implements
            org.springframework.beans.factory.InitializingBean,
            org.springframework.beans.factory.DisposableBean {

        private final ObjectProvider<ModelClientFactory> legacyFactoryProvider;
        private PluginHost host;

        PluginHostLifecycle(ObjectProvider<ModelClientFactory> legacyFactoryProvider) {
            this.legacyFactoryProvider = legacyFactoryProvider;
        }

        @Override
        public void afterPropertiesSet() {
            Supplier<ModelClientFactory> fallbackSupplier = () ->
                    legacyFactoryProvider.getIfAvailable(PluginHostConfiguration::defaultLegacyFactory);
            try {
                this.host = PluginHost.create(Paths.getRootDir()).start(fallbackSupplier);
                if (ModelConfiguration.isConfigured()) {
                    LOG.info("Model capability routed through Cordis plugin host; "
                            + "providers={}", host.modelService()
                            .map(DefaultModelService::availableProviders)
                            .orElse(java.util.List.of()));
                } else {
                    LOG.info("Cordis plugin host started without a model profile; "
                            + "service layer remains in legacy static registration mode");
                }
            } catch (RuntimeException ex) {
                LOG.error("Cordis plugin host failed to start; continuing with legacy "
                        + "static model registration", ex);
                ModelServiceRegistry.clear();
                this.host = null;
            }
        }

        @Override
        public void destroy() {
            if (host != null) {
                try {
                    host.stop();
                } catch (RuntimeException ex) {
                    LOG.warn("Cordis plugin host failed to stop cleanly: {}", ex.getMessage());
                }
                host = null;
            }
            ModelServiceRegistry.clear();
        }

        /** Public accessor so other Spring beans (e.g. health checks) can inspect the host. */
        public PluginHost host() {
            return host;
        }
    }

    private static ModelClientFactory defaultLegacyFactory() {
        return new ModelClientFactory() {
            @Override
            public String providerName() {
                return "JiuwenSwarmOpenAI";
            }

            @Override
            public com.openjiuwen.core.foundation.llm.modelclients.BaseModelClient create(
                    com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig mc,
                    com.openjiuwen.core.foundation.llm.schema.ModelClientConfig cc) {
                return new com.openjiuwen.swarm.server.agent.SwarmOpenAiCompatibleModelClient(mc, cc);
            }
        };
    }
}

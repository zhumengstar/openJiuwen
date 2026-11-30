/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.config;

import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.extensions.AgentServerHookEvents;
import com.openjiuwen.swarm.common.extensions.DefaultExtensionManager;
import com.openjiuwen.swarm.common.extensions.DefaultExtensionRegistry;
import com.openjiuwen.swarm.common.extensions.ExtensionConfig;
import com.openjiuwen.swarm.common.extensions.ExtensionManager;
import com.openjiuwen.swarm.common.extensions.ExtensionRegistry;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Spring composition root for the extension runtime. */
@Configuration
public class ExtensionRuntimeConfiguration {
    @Bean
    ExtensionRegistry extensionRegistry() {
        return new DefaultExtensionRegistry(new ExtensionConfig(
            Config.getConfig(), LoggerFactory.getLogger("com.openjiuwen.swarm.extensions")));
    }

    @Bean
    ExtensionManager extensionManager(ExtensionRegistry registry) {
        return new DefaultExtensionManager(registry);
    }

    @Bean
    SmartLifecycle extensionRuntimeLifecycle(ExtensionManager manager, ExtensionRegistry registry) {
        return new SmartLifecycle() {
            private volatile boolean running;

            @Override
            public void start() {
                manager.loadAllExtensions().join();
                registry.trigger(AgentServerHookEvents.AGENT_SERVER_STARTED, null).join();
                running = true;
            }

            @Override
            public void stop() {
                if (!running) return;
                try {
                    registry.trigger(AgentServerHookEvents.AGENT_SERVER_STOPPED, null).join();
                } finally {
                    manager.shutdownAllExtensions().join();
                    running = false;
                }
            }

            @Override
            public boolean isRunning() {
                return running;
            }

            @Override
            public int getPhase() {
                return Integer.MIN_VALUE + 100;
            }
        };
    }
}

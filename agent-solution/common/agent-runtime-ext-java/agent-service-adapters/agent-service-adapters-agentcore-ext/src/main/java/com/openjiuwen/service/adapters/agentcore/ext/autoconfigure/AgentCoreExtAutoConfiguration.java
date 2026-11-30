/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.autoconfigure;

import com.openjiuwen.service.adapters.agentcore.ext.external.RemoteA2aToolInstaller;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentInstanceManager;
import com.openjiuwen.service.adapters.agentcore.ext.extension.AgentInstanceCustomizer;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubManager;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.hosting.HostedRemoteAgentCatalogs;
import com.openjiuwen.service.app.hosting.HostedRuntimeAssembler;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.hosting.HostedSharedLifecycle;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Auto-configuration for AgentCore extension adapters.
 *
 * @since 2026-06-30
 */
@AutoConfiguration
public class AgentCoreExtAutoConfiguration {
    @Bean
    @ConditionalOnBean(HostedAgentDefinitions.class)
    HostedRuntimeAssembler.Extension hostedInstanceCustomization(
            ObjectProvider<AgentInstanceCustomizer> customizers) {
        List<AgentInstanceCustomizer> ordered = customizers.orderedStream().toList();
        return new HostedRuntimeAssembler.Extension() {
            @Override
            public void configureHandler(HostedRuntimeAssembler.Assembly assembly) {
                if (assembly.handler() instanceof JiuwenCoreAgentExtHandler handler) {
                    handler.configureInstanceCustomization(assembly.agentId(), ordered);
                }
            }
        };
    }

    @Bean
    @ConditionalOnMissingBean
    RemoteA2aToolInstaller remoteA2aToolInstaller(ObjectProvider<A2ARemoteAgentCardRegistry> registry) {
        return RemoteA2aToolInstaller.create(registry.getIfAvailable());
    }

    @Bean
    @ConditionalOnBean(HostedAgentDefinitions.class)
    HostedRuntimeAssembler.Extension hostedRemoteToolsAssembly(HostedRemoteAgentCatalogs catalogs) {
        return new HostedRuntimeAssembler.Extension() {
            @Override
            public void configureHandler(HostedRuntimeAssembler.Assembly assembly) {
                if (assembly.handler() instanceof JiuwenCoreAgentExtHandler handler
                        && catalogs.hasLocalConfiguration(assembly.agentId())) {
                    assembly.component(A2ARemoteAgentCardRegistry.class).ifPresent(catalog ->
                            handler.setRemoteA2aToolInstaller(RemoteA2aToolInstaller.create(catalog)));
                }
            }
        };
    }

    @Bean
    @ConditionalOnBean(HostedAgentDefinitions.class)
    HostedSharedLifecycle hostedExtLifecycle() {
        return new HostedSharedLifecycle() {
            private final List<SkillHubManager> managers = new ArrayList<>();

            private final List<SkillHubManager> started = new ArrayList<>();

            @Override
            public void prepare(String applicationName, HostedAgentDefinitions definitions) {
                Set<AgentInstanceManager> taskManagers = Collections.newSetFromMap(new IdentityHashMap<>());
                Set<SkillHubManager> skillManagers = Collections.newSetFromMap(new IdentityHashMap<>());
                for (var entry : definitions.entries()) {
                    if (entry.handler() instanceof JiuwenCoreAgentExtHandler handler) {
                        AgentInstanceManager manager = handler.hostedAgentManager();
                        if (manager != null && !taskManagers.add(manager)) {
                            throw new IllegalStateException("Hosted handlers must not share an AgentInstanceManager");
                        }
                        SkillHubManager skills = handler.hostedSkillHubManager();
                        if (skills != null && skillManagers.add(skills)) {
                            managers.add(skills);
                        }
                    }
                }
            }

            @Override
            public void start() {
                for (SkillHubManager manager : managers) {
                    started.add(manager);
                    manager.start();
                }
            }

            @Override
            public void stop() {
                RuntimeException failure = null;
                for (int i = started.size() - 1; i >= 0; i--) {
                    try {
                        started.get(i).stop();
                    } catch (RuntimeException ex) {
                        if (failure == null) {
                            failure = ex;
                        } else {
                            failure.addSuppressed(ex);
                        }
                    }
                }
                started.clear();
                if (failure != null) {
                    throw new IllegalStateException("Failed to stop hosted SkillHub managers", failure);
                }
            }
        };
    }
}

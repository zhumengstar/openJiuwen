/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.service.adapters.agentcore.agentfw.CoreRunnerLifecycleCoordinator;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentInstanceManager;
import com.openjiuwen.service.adapters.agentcore.ext.extension.AgentInstanceCustomizer;
import com.openjiuwen.service.app.autoconfigure.A2AAutoConfiguration;
import com.openjiuwen.service.app.autoconfigure.HostedRuntimeAutoConfiguration;
import com.openjiuwen.service.app.config.DefaultAgentServiceIdentity;
import com.openjiuwen.service.app.hosting.HostedLifecycleCoordinator;
import com.openjiuwen.service.app.hosting.HostedRuntimeCatalog;
import com.openjiuwen.service.app.lifecycle.ActiveStreamInterruptor;
import com.openjiuwen.service.app.lifecycle.AgentLifecycleHooks;
import com.openjiuwen.service.app.lifecycle.DefaultAgentReadiness;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.lifecycle.AgentServiceIdentity;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.List;

/**
 * Verifies Spring ordering and Hosted binding of instance customizers.
 *
 * @since 0.1.2
 */
class AgentInstanceCustomizerAssemblyTest {
    @Test
    void springCollectsOrderedBeansAndUsesServiceId() {
        try (var core = mockStatic(Runner.class)) {
            new ApplicationContextRunner().withUserConfiguration(OrderedExtensions.class)
                    .withBean(JiuwenCoreAgentExtHandler.class,
                            () -> new JiuwenCoreAgentExtHandler(mock(BaseAgent.class)))
                    .withPropertyValues("openjiuwen.service.agent-id=service-a")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        var handler = context.getBean(JiuwenCoreAgentExtHandler.class);
                        try {
                            assertThat(context.getBean(Events.class).entries).isEmpty();
                            handler.start();
                            handler.start();
                            assertThat(context.getBean(Events.class).entries)
                                    .containsExactly("first:service-a", "second:service-a");
                        } finally {
                            handler.stop();
                        }
                    });
        }
    }

    @Test
    void serviceIdIsRequiredOnlyWhenCustomizerExists() {
        try (var core = mockStatic(Runner.class)) {
            new ApplicationContextRunner()
                    .withBean(JiuwenCoreAgentExtHandler.class,
                            () -> new JiuwenCoreAgentExtHandler(new Object()))
                    .run(context -> {
                        var handler = context.getBean(JiuwenCoreAgentExtHandler.class);
                        try {
                            handler.start();
                        } finally {
                            handler.stop();
                        }
                    });
            new ApplicationContextRunner().withUserConfiguration(OrderedExtensions.class)
                    .withBean(JiuwenCoreAgentExtHandler.class,
                            () -> new JiuwenCoreAgentExtHandler(mock(BaseAgent.class)))
                    .run(context -> assertThatThrownBy(context.getBean(JiuwenCoreAgentExtHandler.class)::start)
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("business agent ID"));
        }
    }

    @Test
    void hostedHandlersGetEntryIdsAndIndependentManagers() {
        try (var core = mockStatic(Runner.class)) {
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(HostedRuntimeAutoConfiguration.class,
                            A2AAutoConfiguration.class, AgentCoreExtAutoConfiguration.class))
                    .withUserConfiguration(OrderedExtensions.class, HostedHandlers.class)
                    .withPropertyValues("spring.application.name=instance-customization")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
                        try {
                            lifecycle.runInitPhase();
                            var catalog = context.getBean(HostedRuntimeCatalog.class);
                            assertThat(context.getBeansOfType(JiuwenCoreAgentExtHandler.class)).isEmpty();
                            var first = catalog.resolve("a").handler();
                            var second = catalog.resolve("b").handler();
                            ServeRequest request = new ServeRequest();
                            request.setConversationId("same-conversation");
                            var tokenA = first.prepareTask(request);
                            var tokenB = second.prepareTask(request);
                            assertThat(context.getBean(Events.class).entries)
                                    .containsExactly("first:a", "second:a", "first:b", "second:b");
                            first.completeTask(tokenA);
                            second.completeTask(tokenB);
                        } finally {
                            lifecycle.runShutdownPhase();
                        }
                    });
        }
    }

    static class Events {
        final List<String> entries = new ArrayList<>();
    }

    @Configuration(proxyBeanMethods = false)
    static class OrderedExtensions {
        @Bean
        Events events() {
            return new Events();
        }

        @Bean
        @Order(20)
        AgentInstanceCustomizer second(Events events) {
            return (id, agent) -> events.entries.add("second:" + id);
        }

        @Bean
        @Order(10)
        AgentInstanceCustomizer first(Events events) {
            return (id, agent) -> events.entries.add("first:" + id);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class HostedHandlers {
        @Bean
        CoreRunnerLifecycleCoordinator coreLifecycle() {
            return new CoreRunnerLifecycleCoordinator(null, null);
        }

        @Bean
        AgentServiceIdentity identity(Environment environment) {
            return new DefaultAgentServiceIdentity(environment);
        }

        @Bean
        DefaultAgentReadiness readiness() {
            return new DefaultAgentReadiness();
        }

        @Bean
        AgentLifecycleHooks hooks() {
            return new AgentLifecycleHooks(List.of(), List.of(), List.of());
        }

        @Bean
        ActiveStreamInterruptor interruptor(ObjectProvider<ServeOrchestrator> orchestrator) {
            return new ActiveStreamInterruptor(orchestrator, List.of());
        }

        @Bean
        HostedAgentDefinitions definitions() {
            return HostedAgentDefinitions.builder().add("a", handler()).add("b", handler()).build();
        }

        private static JiuwenCoreAgentExtHandler handler() {
            var handler = new JiuwenCoreAgentExtHandler(new Object());
            handler.setAgentManager(new AgentInstanceManager(new AgentFactory() {
                @Override
                public Object create() {
                    return mock(BaseAgent.class);
                }

                @Override
                public void destroy(Object agent) {
                    // Mock agents have no resources.
                }
            }));
            return handler;
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.custom.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.autoconfigure.A2AAutoConfiguration;
import com.openjiuwen.service.app.autoconfigure.HostedRuntimeAutoConfiguration;
import com.openjiuwen.service.app.config.DefaultAgentServiceIdentity;
import com.openjiuwen.service.app.hosting.HostedLifecycleCoordinator;
import com.openjiuwen.service.app.hosting.HostedRuntimeCatalog;
import com.openjiuwen.service.app.lifecycle.ActiveStreamInterruptor;
import com.openjiuwen.service.app.lifecycle.AgentLifecycleHooks;
import com.openjiuwen.service.app.lifecycle.DefaultAgentReadiness;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.lifecycle.AgentServiceIdentity;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Verifies Custom REST keeps the default hosted target and the existing SPI contract.
 *
 * @since 2026-09-10
 */
class HostedCustomRestTest {
    @Test
    void customBridgeUsesDefaultAndPreservesSpiContext() {
        var runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        A2AAutoConfiguration.class, HostedRuntimeAutoConfiguration.class))
                .withUserConfiguration(Dependencies.class).withPropertyValues("spring.application.name=custom-hosted");
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
            lifecycle.runInitPhase();
            var catalog = context.getBean(HostedRuntimeCatalog.class);
            var adapter = mock(CustomRestProtocolAdapter.class);
            var params = MessageSendParams.builder().message(Message.builder().role(Message.Role.ROLE_USER)
                    .contextId("business-session").parts(new TextPart("hello")).build()).build();
            when(adapter.toA2ARequest(any())).thenReturn(new CustomRestProtocolAdapter.A2ASendCommand(params, false));
            when(adapter.fromA2ATask(any(), any())).thenAnswer(invocation -> invocation.getArgument(0));
            var bridge = new CustomRestA2ABridge(adapter, context.getBean(RequestHandler.class),
                    context.getBean(TaskStore.class), context.getBean(DefaultAgentReadiness.class));
            var customContext = new CustomRestProtocolAdapter.Context(Map.of(), Map.of(),
                    Map.of("agentId", List.of("other")), Map.of("agent_id", "other"), List.of());
            var task = assertInstanceOf(Task.class, bridge.executeBlocking(bridge.prepare(customContext, true)));
            assertThat(task.contextId()).isEqualTo("business-session");
            assertThat(catalog.resolve("default").taskStore().get(task.id())).isNotNull();
            assertThat(catalog.resolve("other").taskStore().get(task.id())).isNull();
            assertThat(assertInstanceOf(Echo.class, catalog.resolve("default").handler()).calls).hasValue(1);
            assertThat(assertInstanceOf(Echo.class, catalog.resolve("other").handler()).calls).hasValue(0);
            lifecycle.runShutdownPhase();
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class Dependencies {
        @Bean
        HostedAgentDefinitions definitions() {
            return HostedAgentDefinitions.builder().add("default", new Echo()).add("other", new Echo()).build();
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
    }

    static class Echo implements AgentHandler {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public void start() {
        }

        @Override
        public void stop() {
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            calls.incrementAndGet();
            return new QueryResponse(Map.of("content", "answer"), request.getConversationId());
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            calls.incrementAndGet();
            observer.onNext(new QueryChunk("chunk", Map.of("content", "answer")));
            observer.onComplete();
        }
    }
}

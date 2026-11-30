/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.openjiuwen.service.app.autoconfigure.A2AAutoConfiguration;
import com.openjiuwen.service.app.autoconfigure.AgentServiceAutoConfiguration;
import com.openjiuwen.service.app.config.DefaultAgentServiceIdentity;
import com.openjiuwen.service.app.config.LifecycleProperties;
import com.openjiuwen.service.app.lifecycle.ActiveStreamInterruptor;
import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.lifecycle.AgentLifecycleHooks;
import com.openjiuwen.service.app.lifecycle.AgentLifecycleManager;
import com.openjiuwen.service.app.lifecycle.DefaultAgentReadiness;
import com.openjiuwen.service.app.lifecycle.InitPhaseExecutor;
import com.openjiuwen.service.app.lifecycle.ShutdownPhaseExecutor;
import com.openjiuwen.service.bus.consumer.registry.RegistryV2RegistrationClient;
import com.openjiuwen.service.bus.consumer.registry.RuntimeRegistryReadiness;
import com.openjiuwen.service.bus.consumer.runtime.BrokerConsumerLifecycle;
import com.openjiuwen.service.spec.lifecycle.AgentReadiness;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * Exercises HTTP-only registration with the real runtime initialization
 * executor against the RDC unified API v2 registration face; the registration
 * client is a mock so assembly tests issue no network traffic.
 *
 * @since 2026-09-20
 */
class RuntimeRegistryAutoConfigurationTest {
    private final AgentHandler handler = mock(AgentHandler.class);

    private final RegistryV2RegistrationClient registrationClient = mock(RegistryV2RegistrationClient.class);

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RuntimeRegistryAutoConfiguration.class))
            .withUserConfiguration(RuntimeLifecycleFixture.class)
            .withBean(AgentHandler.class, () -> handler)
            .withBean(RegistryV2RegistrationClient.class, () -> registrationClient)
            .withPropertyValues("openjiuwen.service.registry.registration.enabled=true",
                    "openjiuwen.service.service-id=service-a",
                    "openjiuwen.service.registry.base-url=http://rdc:8092",
                    "openjiuwen.service.registry.token=token-1",
                    "openjiuwen.service.registry.tenant-id=tenant-a",
                    "openjiuwen.service.registry.registration.card-source=local",
                    "openjiuwen.service.registry.registration.card-json="
                            + "{\"name\":\"Display\",\"version\":\"business\"}",
                    "openjiuwen.service.registry.registration.address=127.0.0.1",
                    "openjiuwen.service.registry.registration.port=8090",
                    "openjiuwen.service.registry.registration.contract-version=protocol");

    @Test
    void realRuntimeAutoConfigurationUsesOneLifecycle() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(
                AgentServiceAutoConfiguration.class, A2AAutoConfiguration.class,
                RuntimeRegistryAutoConfiguration.class))
                .withBean(AgentHandler.class, () -> handler)
                .withBean(RegistryV2RegistrationClient.class, () -> registrationClient)
                .withPropertyValues("openjiuwen.service.registry.registration.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(AgentReadiness.class)
                            .hasSingleBean(DefaultAgentReadiness.class).hasSingleBean(AgentLifecycleManager.class);
                    assertThat(context.getBean(AgentReadiness.class)).isInstanceOf(RuntimeRegistryReadiness.class);
                });
    }

    @Test
    void httpOnlyInitializesHandlerBeforeRegisteringAndReady() {
        runner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(AgentReadiness.class)
                    .hasSingleBean(DefaultAgentReadiness.class).hasSingleBean(AgentLifecycleManager.class)
                    .doesNotHaveBean(BrokerConsumerLifecycle.class);
            verify(handler, never()).start();
            var readiness = context.getBean(AgentReadiness.class);
            doAnswer(invocation -> {
                verify(handler).start();
                assertThat(readiness.isAgentLoaded()).isFalse();
                return new RegistryV2RegistrationClient.RegistrationAck("i-derived", 10, 30);
            }).when(registrationClient).register(any());
            context.getBean(AgentLifecycleManager.class).runInitPhase();
            assertThat(readiness.isAgentLoaded()).isTrue();
            verify(registrationClient).register(any());
        });
        verify(registrationClient).deregister(any(), any(), any());
    }

    @Test
    void missingAccessParametersFailAtAssembly() {
        assemblyRunner().withPropertyValues("openjiuwen.service.registry.base-url=",
                "openjiuwen.service.registry.token=").run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("openjiuwen.service.registry.base-url");
                });
    }

    @Test
    void missingTenantFailsAtAssembly() {
        assemblyRunner().withPropertyValues("openjiuwen.service.registry.tenant-id=").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .hasMessageContaining("openjiuwen.service.registry.tenant-id");
        });
    }

    @Test
    void disabledDoesNotReplaceRuntimeLifecycle() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(RuntimeRegistryAutoConfiguration.class))
                .run(context -> assertThat(context).doesNotHaveBean(RuntimeRegistryReadiness.class)
                        .doesNotHaveBean(AgentLifecycleManager.class));
    }

    @Test
    void customReadinessConflictFailsInsteadOfDoublePublishing() {
        runner.withBean("hostReadiness", AgentReadiness.class, () -> mock(AgentReadiness.class))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("single AgentReadiness");
                });
    }

    @Test
    void invalidCardFailsInitializationWithoutPublishing() {
        runner.withPropertyValues("openjiuwen.service.registry.registration.card-json=[]").run(context -> {
            assertThat(context).hasNotFailed();
            assertThatThrownBy(() -> context.getBean(AgentLifecycleManager.class).runInitPhase())
                    .hasMessageContaining("Card");
            assertThat(context.getBean(AgentReadiness.class).isAgentLoaded()).isFalse();
        });
    }

    private ApplicationContextRunner assemblyRunner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RuntimeRegistryAutoConfiguration.class))
                .withUserConfiguration(RuntimeLifecycleFixture.class)
                .withBean(AgentHandler.class, () -> handler)
                .withPropertyValues("openjiuwen.service.registry.registration.enabled=true",
                        "openjiuwen.service.service-id=service-a",
                        "openjiuwen.service.registry.base-url=http://rdc:8092",
                        "openjiuwen.service.registry.token=token-1",
                        "openjiuwen.service.registry.tenant-id=tenant-a");
    }

    @Configuration(proxyBeanMethods = false)
    static class RuntimeLifecycleFixture {
        @Bean
        InitPhaseExecutor initPhaseExecutor(RuntimeRegistryReadiness readiness, ObjectProvider<AgentHandler> handlers) {
            return new InitPhaseExecutor(new DefaultAgentServiceIdentity("test"),
                    new AgentLifecycleHooks(List.of(), List.of(), List.of()), readiness, handlers,
                    new LifecycleProperties());
        }

        @Bean
        ShutdownPhaseExecutor shutdownPhaseExecutor(RuntimeRegistryReadiness readiness,
                ObjectProvider<AgentHandler> handlers) {
            return new ShutdownPhaseExecutor(new DefaultAgentServiceIdentity("test"),
                    new AgentLifecycleHooks(List.of(), List.of(), List.of()), readiness,
                    new ActiveStreamRegistry(), handlers, new LifecycleProperties());
        }

        @Bean
        ActiveStreamInterruptor activeStreamInterruptor() {
            return mock(ActiveStreamInterruptor.class);
        }
    }
}

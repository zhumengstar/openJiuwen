/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.autoconfigure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.app.lifecycle.ActiveStreamInterruptor;
import com.openjiuwen.service.app.lifecycle.AgentLifecycleManager;
import com.openjiuwen.service.app.lifecycle.DefaultAgentLifecycleManager;
import com.openjiuwen.service.app.lifecycle.InitPhaseExecutor;
import com.openjiuwen.service.app.lifecycle.ShutdownPhaseExecutor;
import com.openjiuwen.service.bus.consumer.registry.RegistryV2RegistrationClient;
import com.openjiuwen.service.bus.consumer.registry.RuntimeAgentRegistration;
import com.openjiuwen.service.bus.consumer.registry.RuntimeAgentRegistrationFactory;
import com.openjiuwen.service.bus.consumer.registry.RuntimeRegistrationSpec;
import com.openjiuwen.service.bus.consumer.registry.RuntimeRegistryLifecycleManager;
import com.openjiuwen.service.bus.consumer.registry.RuntimeRegistryReadiness;
import com.openjiuwen.service.bus.consumer.runtime.BrokerConsumerLifecycle;
import com.openjiuwen.service.spec.lifecycle.AgentReadiness;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Installs runtime-owned readiness and registration independently of Bus
 * enablement. Registration publishes through the RDC unified API v2 face
 * (FEAT-048 v2 A1/A2/A3) with the access settings of
 * {@link RuntimeRegistrationProperties}; no registry SPI artifact is involved.
 *
 * @since 2026-09-20
 */
@AutoConfiguration(beforeName = "com.openjiuwen.service.app.autoconfigure.AgentServiceAutoConfiguration")
@ConditionalOnExpression("${openjiuwen.service.bus.consumer.enabled:false}"
        + " or ${openjiuwen.service.registry.registration.enabled:false}")
@EnableConfigurationProperties(RuntimeRegistrationProperties.class)
public class RuntimeRegistryAutoConfiguration {
    /**
     * Creates the RDC unified API v2 registration client from the shared
     * access settings; misconfiguration fails the startup before any network
     * call.
     *
     * @param properties registry access and registration settings
     * @return the registration client
     */
    @Bean
    @ConditionalOnMissingBean(RegistryV2RegistrationClient.class)
    @ConditionalOnProperty(prefix = "openjiuwen.service.registry.registration", name = "enabled",
            havingValue = "true")
    RegistryV2RegistrationClient registryV2RegistrationClient(RuntimeRegistrationProperties properties) {
        requireAccess(properties);
        return new RegistryV2RegistrationClient(properties.getBaseUrl(), properties.getToken());
    }

    @Bean
    RuntimeRegistryReadiness runtimeRegistryReadiness() {
        return new RuntimeRegistryReadiness();
    }

    @Bean
    @ConditionalOnProperty(prefix = "openjiuwen.service.registry.registration", name = "enabled",
            havingValue = "true")
    RuntimeAgentRegistrationFactory runtimeAgentRegistrationFactory(Environment environment) {
        return new RuntimeAgentRegistrationFactory(environment, new ObjectMapper());
    }

    @Bean
    @ConditionalOnMissingBean(name = "agentRegistrationSupplier")
    @ConditionalOnProperty(prefix = "openjiuwen.service.registry.registration", name = "enabled",
            havingValue = "true")
    Supplier<RuntimeRegistrationSpec> agentRegistrationSupplier(RuntimeAgentRegistrationFactory factory) {
        return factory::create;
    }

    @Bean
    @ConditionalOnProperty(prefix = "openjiuwen.service.registry.registration", name = "enabled",
            havingValue = "true")
    RuntimeAgentRegistration runtimeAgentRegistration(RegistryV2RegistrationClient client,
            @Qualifier("agentRegistrationSupplier") Supplier<RuntimeRegistrationSpec> supplier,
            RuntimeAgentRegistrationFactory factory) {
        return new RuntimeAgentRegistration(client, supplier, factory);
    }

    @Bean(destroyMethod = "runShutdownPhase")
    RuntimeRegistryLifecycleManager runtimeRegistryLifecycleManager(ConfigurableListableBeanFactory beans,
            RuntimeRegistryReadiness readiness, Optional<RuntimeAgentRegistration> registration,
            Optional<BrokerConsumerLifecycle> consumer, Environment environment) {
        boolean bus = environment.getProperty("openjiuwen.service.bus.consumer.enabled", Boolean.class, false);
        if (bus && consumer.isEmpty()) {
            throw new IllegalStateException("BrokerConsumerLifecycle is required when Bus is enabled");
        }
        AgentLifecycleManager delegate = new DefaultAgentLifecycleManager(beans.getBean(InitPhaseExecutor.class),
                beans.getBean(ShutdownPhaseExecutor.class), beans.getBean(ActiveStreamInterruptor.class));
        return new RuntimeRegistryLifecycleManager(delegate, readiness, registration, consumer);
    }

    @Bean
    SmartInitializingSingleton runtimeRegistryAssemblyCheck(ConfigurableListableBeanFactory beans) {
        return () -> {
            Map<String, AgentReadiness> readiness = beans.getBeansOfType(AgentReadiness.class);
            Map<String, AgentLifecycleManager> managers = beans.getBeansOfType(AgentLifecycleManager.class);
            if (readiness.size() != 1 || !readiness.containsKey("runtimeRegistryReadiness")) {
                throw new IllegalStateException("Runtime registry requires its single AgentReadiness bean");
            }
            if (managers.size() != 1 || !managers.containsKey("runtimeRegistryLifecycleManager")) {
                throw new IllegalStateException("Runtime registry requires its single AgentLifecycleManager bean");
            }
        };
    }

    private static void requireAccess(RuntimeRegistrationProperties properties) {
        if (isBlank(properties.getBaseUrl()) || isBlank(properties.getToken())) {
            throw new IllegalStateException("Runtime registration is enabled but the RDC access parameters are "
                    + "missing: openjiuwen.service.registry.base-url and .token must both be set");
        }
        if (isBlank(properties.getTenantId())) {
            throw new IllegalStateException("Runtime registration is enabled but the tenant is missing: "
                    + "openjiuwen.service.registry.tenant-id must be set");
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}

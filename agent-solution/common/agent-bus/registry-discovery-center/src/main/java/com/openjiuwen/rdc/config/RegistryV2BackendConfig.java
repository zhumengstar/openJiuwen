/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.config;

import com.openjiuwen.rdc.api.v2.RegistryUnifiedProperties;
import com.openjiuwen.rdc.backend.nacos.NacosBackendAdapter;
import com.openjiuwen.rdc.backend.nacos.NacosBackendCapabilityGate;
import com.openjiuwen.rdc.backend.nacos.NacosBackendProperties;
import com.openjiuwen.rdc.backend.nacos.NacosCardConfigPublisher;
import com.openjiuwen.rdc.backend.nacos.NacosInstanceNamingRegistrar;
import com.openjiuwen.rdc.backend.nacos.NacosNamespaceClients;
import com.openjiuwen.rdc.backend.nacos.RdcMetaConfigStore;
import com.openjiuwen.rdc.backend.self.SelfBackendAdapter;
import com.openjiuwen.rdc.core.DefaultRegistryFacade;
import com.openjiuwen.rdc.core.HeartbeatPolicy;
import com.openjiuwen.rdc.core.RegistrationPathGuard;
import com.openjiuwen.rdc.core.RegistryBackend;
import com.openjiuwen.rdc.core.RegistryFacade;
import com.openjiuwen.rdc.core.RouteHandleIssuer;
import com.openjiuwen.rdc.repository.AgentRegistryRepository;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * Composition root of the unified registry API v2 (FEAT-048 L2 §4.3/§6.3):
 * binds the configured backend ({@code self} store-backed or {@code nacos}
 * cluster-backed, gate-checked), the registration-path guard, the heartbeat
 * contract and the route-handle issuer into the facade. This is the only v2
 * class allowed to see both the backend and the repository.
 *
 * @since 0.1.0 (2026)
 */
@Configuration
@EnableConfigurationProperties({RegistryUnifiedProperties.class, NacosBackendProperties.class})
public class RegistryV2BackendConfig {
    /**
     * Builds the registration-path policy guard.
     *
     * @param properties the unified API properties
     * @return the guard over the configured paths
     */
    @Bean
    public RegistrationPathGuard registryV2PathGuard(RegistryUnifiedProperties properties) {
        return new RegistrationPathGuard(properties.getRegistrationPaths());
    }

    /**
     * Builds the route-handle issuer from the configured signing secret.
     *
     * @param properties the unified API properties
     * @return the issuer using the explicitly configured signing secret
     * @throws IllegalStateException when the signing secret is missing, blank, too short
     *         or the historical public development secret
     */
    @Bean
    public RouteHandleIssuer routeHandleIssuer(RegistryUnifiedProperties properties) {
        return new RouteHandleIssuer(properties.getRouteHandleSecret());
    }

    /**
     * Builds the heartbeat contract issued to registered instances.
     *
     * @param properties the unified API properties
     * @return the heartbeat policy
     */
    @Bean
    public HeartbeatPolicy registryV2HeartbeatPolicy(RegistryUnifiedProperties properties) {
        return new HeartbeatPolicy(properties.getHeartbeat().getIntervalSeconds(),
                properties.getHeartbeat().getTtlSeconds());
    }

    /**
     * Binds the self backend adapter over the JDBC registry store: the
     * historical default (backend=self or unset, {@link SelfBackendCondition}).
     * Declared separately from the nacos backend so the repository is a
     * parameter of this method only — a {@code backend=nacos} deployment never
     * needs the {@code DataSource}/{@code Flyway}/{@code AgentRegistryRepository}
     * chain to come up.
     *
     * @param properties the unified API properties
     * @param repository the registry repository (self backend store)
     * @return the backend adapter
     */
    @Bean
    @Conditional(SelfBackendCondition.class)
    public RegistryBackend selfBackend(RegistryUnifiedProperties properties,
            AgentRegistryRepository repository) {
        return new SelfBackendAdapter(repository, properties.getDrainingGraceSeconds());
    }

    /**
     * Binds the nacos backend stack behind the readiness gate (FEAT-048 L2
     * §6.4): static configuration fails fast here, the per-namespace
     * capability probe runs on first client use. The ghost sweeper TTL follows
     * the heartbeat contract's TTL so an instance that stops heartbeating is
     * evicted from Nacos once its freshness entry lapses.
     *
     * @param properties the unified API properties
     * @param nacosProperties the nacos backend properties
     * @return the nacos backend adapter
     */
    @Bean
    @ConditionalOnProperty(name = "openjiuwen.registry.backend", havingValue = "nacos")
    public RegistryBackend nacosBackend(RegistryUnifiedProperties properties,
            NacosBackendProperties nacosProperties) {
        return nacosBackend(nacosProperties, properties.getHeartbeat().getTtlSeconds() * 1000L);
    }

    /**
     * Builds the nacos backend stack behind the readiness gate (FEAT-048 L2
     * §6.4): static configuration fails fast here, the per-namespace
     * capability probe runs on first client use. The ghost sweeper TTL follows
     * the heartbeat contract's TTL so an instance that stops heartbeating is
     * evicted from Nacos once its freshness entry lapses.
     *
     * @param nacosProperties the nacos backend properties
     * @param heartbeatTtlMillis the heartbeat TTL in millis, mirrored into the
     *        ghost sweeper's freshness window
     * @return the nacos backend adapter
     */
    private NacosBackendAdapter nacosBackend(NacosBackendProperties nacosProperties, long heartbeatTtlMillis) {
        NacosBackendCapabilityGate.ResolvedNacosConfig resolved = NacosBackendCapabilityGate.verify(nacosProperties);
        NacosNamespaceClients clients = NacosNamespaceClients.sdk(resolved.serverAddr(), resolved.username(),
                resolved.password(), resolved.namespaceMapper(), nacosProperties.isRequireAiCapability());
        RdcMetaConfigStore metaStore = new RdcMetaConfigStore(clients,
                nacosProperties.getMeta().getDataIdPrefix(), nacosProperties.getMeta().getGroup());
        long sweepIntervalMillis = Math.max(1_000L, heartbeatTtlMillis / 3);
        return new NacosBackendAdapter(clients, metaStore, new NacosCardConfigPublisher(clients),
                new NacosInstanceNamingRegistrar(clients), heartbeatTtlMillis, sweepIntervalMillis);
    }

    /**
     * Builds the unified facade over the bound backend.
     *
     * @param backend the bound backend adapter
     * @param pathGuard the registration-path policy
     * @param heartbeatPolicy the heartbeat contract
     * @param issuer the route-handle issuer
     * @return the unified facade
     */
    @Bean
    public RegistryFacade registryFacade(RegistryBackend backend, RegistrationPathGuard pathGuard,
            HeartbeatPolicy heartbeatPolicy, RouteHandleIssuer issuer) {
        return new DefaultRegistryFacade(backend, pathGuard, heartbeatPolicy, issuer);
    }
}

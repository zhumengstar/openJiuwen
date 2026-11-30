/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.config;

import lombok.Data;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Binds {@code openjiuwen.service.a2a.registry.*}: the two direct-mode
 * switches, the candidate call-address policy, the deployment-injected
 * registration address, and the unified-registry access parameters
 * (FEAT-062 L2 §6). Both switches default to {@code false}; the switches are
 * orthogonal and only take effect after a restart.
 *
 * @since 0.1.4
 */
@ConfigurationProperties(prefix = "openjiuwen.service.a2a.registry")
@Data
public class RegistryProperties {
    /** Discovery-face switch and candidate call-address policy. */
    private DiscoveryProperties discovery = new DiscoveryProperties();

    /** Registration-face switch and deployment-injected routing address. */
    private RegistrationProperties registration = new RegistrationProperties();

    /** Base URL of the unified registry service. */
    private String baseUrl;

    /** Shared Bearer service token, configured as ciphertext. */
    private String token;

    /** Tenant identifier carried as the {@code X-Tenant-ID} header. */
    private String tenantId;

    /**
     * Discovery-face configuration ({@code registry.discovery.*}).
     */
    @Data
    public static class DiscoveryProperties {
        /** Catalog dynamic-merge switch; {@code false} keeps the pure static catalog. */
        private boolean enabled = false;

        /**
         * Candidate call-address policy: {@code resolve} is the direct mode
         * (candidate URLs come from D4 route-handle resolution, the default),
         * {@code declared} is the gateway mode (candidate URLs are the declared
         * card addresses, collapsed to one entry per agentId).
         */
        private String callAddressPolicy = "resolve";
    }

    /**
     * Registration-face configuration ({@code registry.registration.*}).
     */
    @Data
    public static class RegistrationProperties {
        /** Instance registration switch; independent of the discovery switch. */
        private boolean enabled = false;

        /**
         * A1 routing-fact address injected by the deployment plane (K8s
         * Downward API {@code ${POD_IP}} placeholder or a cross-boundary
         * Service address); local NIC detection is not supported.
         */
        private String address;

        /** Real listening port of the process (the gateway-origin port in gateway deployments). */
        private Integer port;
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.PropertyKeyConst;
import com.alibaba.nacos.api.ai.AiFactory;
import com.alibaba.nacos.api.ai.AiService;
import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.exception.NacosException;

import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;

/**
 * Per-tenant Nacos client supplier (FEAT-048 L2 §3.5 tenant isolation): every
 * tenant namespace gets one cached {@link ScopedClients} pair (AI service for
 * card/endpoint registration, config service for the meta dataIds). The SDK
 * factory runs the {@code SERVER_AGENT_REGISTRY} capability probe on first
 * use of a namespace (fail-fast, FEAT-048 L2 §6.4).
 *
 * @since 0.1.0 (2026)
 */
@FunctionalInterface
public interface NacosNamespaceClients {
    /**
     * Returns the clients scoped to the tenant's namespace.
     *
     * @param tenantId the caller tenant
     * @return the scoped clients
     */
    ScopedClients forTenant(String tenantId);

    /**
     * One tenant-namespace client pair.
     *
     * @param aiService the official AI service (card release, endpoint register/subscribe)
     * @param configService the config service (meta dataIds)
     */
    record ScopedClients(AiService aiService, ConfigService configService) {
        // 仅规范构造器，无额外成员。
    }

    /**
     * Builds the SDK-backed supplier: clients are created lazily per namespace,
     * cached for the process lifetime, and capability-probed on creation.
     *
     * @param serverAddr the normalized server address list
     * @param username the decrypted username (may be null)
     * @param password the decrypted password (may be null)
     * @param namespaceMapper the tenant → namespace mapper
     * @param requireAiCapability whether to probe {@code SERVER_AGENT_REGISTRY} on creation
     * @return the caching supplier
     */
    static NacosNamespaceClients sdk(String serverAddr, String username, String password,
            TenantNamespaceMapper namespaceMapper, boolean requireAiCapability) {
        return new SdkNamespaceClients(serverAddr, username, password, namespaceMapper, requireAiCapability);
    }

    /**
     * Lazily creates and caches one client pair per namespace.
     */
    final class SdkNamespaceClients implements NacosNamespaceClients {
        private final String serverAddr;

        private final String username;

        private final String password;

        private final TenantNamespaceMapper namespaceMapper;

        private final boolean requireAiCapability;

        private final ConcurrentMap<String, ScopedClients> byNamespace = new ConcurrentHashMap<>();

        private SdkNamespaceClients(String serverAddr, String username, String password,
                TenantNamespaceMapper namespaceMapper, boolean requireAiCapability) {
            this.serverAddr = serverAddr;
            this.username = username;
            this.password = password;
            this.namespaceMapper = namespaceMapper;
            this.requireAiCapability = requireAiCapability;
        }

        @Override
        public ScopedClients forTenant(String tenantId) {
            String namespace = namespaceMapper.toNamespace(tenantId);
            return byNamespace.computeIfAbsent(namespace, ns -> create(namespace));
        }

        private ScopedClients create(String namespace) {
            Properties props = new Properties();
            props.setProperty(PropertyKeyConst.SERVER_ADDR, serverAddr);
            props.setProperty(PropertyKeyConst.NAMESPACE, namespace);
            if (username != null && !username.isBlank()) {
                props.setProperty(PropertyKeyConst.USERNAME, username);
            }
            if (password != null && !password.isBlank()) {
                props.setProperty(PropertyKeyConst.PASSWORD, password);
            }
            try {
                ConfigService configService = NacosFactory.createConfigService(props);
                AiService aiService = AiFactory.createAiService(props);
                NacosAiCapabilityGate.enforce(aiService, requireAiCapability);
                return new ScopedClients(aiService, configService);
            } catch (NacosException ex) {
                throw new IllegalStateException("Nacos client bootstrap failed for namespace '" + namespace
                        + "' — check server-addr reachability and credentials", ex);
            }
        }

        /**
         * Shuts down every cached client pair (best-effort; idempotent).
         */
        public void close() {
            byNamespace.values().forEach(SdkNamespaceClients::shutdownQuietly);
            byNamespace.clear();
        }

        private static void shutdownQuietly(ScopedClients clients) {
            try {
                clients.configService().shutDown();
            } catch (NacosException | RuntimeException ex) {
                // best-effort shutdown; the process is tearing the backend down
            }
            try {
                clients.aiService().shutdown();
            } catch (NacosException | RuntimeException ex) {
                // best-effort shutdown; the process is tearing the backend down
            }
        }
    }

    /**
     * Adapter for a caller-provided scoped-client factory (custom wiring).
     *
     * @param delegate the per-namespace factory
     * @return a supplier delegating to the factory
     */
    static NacosNamespaceClients from(Function<String, ScopedClients> delegate) {
        return delegate::apply;
    }
}

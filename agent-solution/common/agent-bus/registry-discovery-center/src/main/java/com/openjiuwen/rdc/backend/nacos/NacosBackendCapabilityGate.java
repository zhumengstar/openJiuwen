/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import java.util.regex.Pattern;

/**
 * Static readiness gate of the nacos backend (FEAT-048 L2 §6.4): validates
 * the {@code openjiuwen.registry.nacos.*} configuration fail-fast at bean
 * creation — server-addr multi-address normalization, tenant namespace
 * mapping, meta dataId placement naming, and credential decryptability (no
 * plaintext leaks into logs). The runtime {@code SERVER_AGENT_REGISTRY}
 * capability probe runs per namespace on first client use
 * ({@link NacosAiCapabilityGate}).
 *
 * @since 0.1.0 (2026)
 */
public final class NacosBackendCapabilityGate {
    private static final Pattern PLACEMENT_NAMING = Pattern.compile("[A-Za-z0-9._-]+");

    private static final String TEMPLATE_PREFIX = "template:";

    private NacosBackendCapabilityGate() {
        throw new AssertionError("utility class");
    }

    /**
     * The gate-verified wiring values.
     *
     * @param serverAddr the normalized multi-address server list
     * @param namespaceMapper the tenant → namespace mapper
     * @param username the decrypted username, or null
     * @param password the decrypted password, or null
     */
    public record ResolvedNacosConfig(String serverAddr, TenantNamespaceMapper namespaceMapper, String username,
            String password) {
        // 仅规范构造器，无额外成员。
    }

    /**
     * Verifies the static configuration; throws on the first violation.
     *
     * @param properties the nacos backend configuration
     * @return the resolved wiring values
     * @throws IllegalArgumentException when any gate item fails
     */
    public static ResolvedNacosConfig verify(NacosBackendProperties properties) {
        String serverAddr = NacosServerAddrNormalizer.normalize(properties.getServerAddr());
        TenantNamespaceMapper namespaceMapper = namespaceMapper(properties.getNamespaceMapping());
        verifyPlacementNaming(properties.getMeta().getDataIdPrefix(), properties.getMeta().getGroup());
        CredentialDecryptor decryptor = new EncPrefixCredentialDecryptor(properties.isCredentialsEncrypted());
        String username = properties.getUsername() == null || properties.getUsername().isBlank()
                ? null : decryptor.decrypt(properties.getUsername());
        String password = properties.getPassword() == null || properties.getPassword().isBlank()
                ? null : decryptor.decrypt(properties.getPassword());
        return new ResolvedNacosConfig(serverAddr, namespaceMapper, username, password);
    }

    private static TenantNamespaceMapper namespaceMapper(String mapping) {
        if (mapping == null || mapping.isBlank() || "identity".equals(mapping.trim())) {
            return TenantNamespaceMapper.identity();
        }
        String trimmed = mapping.trim();
        if (trimmed.startsWith(TEMPLATE_PREFIX)) {
            return TenantNamespaceMapper.template(trimmed.substring(TEMPLATE_PREFIX.length()).trim());
        }
        throw new IllegalArgumentException("openjiuwen.registry.nacos.namespace-mapping must be 'identity' "
                + "or 'template:{env}-{tenantId}': " + mapping);
    }

    private static void verifyPlacementNaming(String dataIdPrefix, String group) {
        if (dataIdPrefix == null || !PLACEMENT_NAMING.matcher(dataIdPrefix).matches()) {
            throw new IllegalArgumentException("openjiuwen.registry.nacos.meta.data-id-prefix must match "
                    + PLACEMENT_NAMING.pattern() + ": " + dataIdPrefix);
        }
        if (group == null || !PLACEMENT_NAMING.matcher(group).matches()) {
            throw new IllegalArgumentException("openjiuwen.registry.nacos.meta.group must match "
                    + PLACEMENT_NAMING.pattern() + ": " + group);
        }
    }
}

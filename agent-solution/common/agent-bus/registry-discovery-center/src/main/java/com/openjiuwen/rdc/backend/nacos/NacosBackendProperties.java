/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Nacos backend configuration (FEAT-048 L2 §6.1, {@code openjiuwen.registry.nacos.*}):
 * cluster addressing, credentials, tenant namespace mapping and the
 * self-managed meta dataId placement.
 *
 * @since 0.1.0 (2026)
 */
@ConfigurationProperties("openjiuwen.registry.nacos")
public class NacosBackendProperties {
    private String serverAddr;

    private String username;

    private String password;

    private boolean credentialsEncrypted;

    private String namespaceMapping = "identity";

    private boolean requireAiCapability = true;

    private final Meta meta = new Meta();

    public String getServerAddr() {
        return serverAddr;
    }

    public void setServerAddr(String serverAddr) {
        this.serverAddr = serverAddr;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public boolean isCredentialsEncrypted() {
        return credentialsEncrypted;
    }

    public void setCredentialsEncrypted(boolean credentialsEncrypted) {
        this.credentialsEncrypted = credentialsEncrypted;
    }

    /**
     * Tenant → namespace mapping: {@code identity} or {@code template:{env}-{tenantId}}.
     *
     * @return the mapping spec
     */
    public String getNamespaceMapping() {
        return namespaceMapping;
    }

    public void setNamespaceMapping(String namespaceMapping) {
        this.namespaceMapping = namespaceMapping;
    }

    public boolean isRequireAiCapability() {
        return requireAiCapability;
    }

    public void setRequireAiCapability(boolean requireAiCapability) {
        this.requireAiCapability = requireAiCapability;
    }

    public Meta getMeta() {
        return meta;
    }

    /**
     * Self-managed meta dataId placement ({@code rdc-meta:{tenantId}:{agentId}:{instanceId}},
     * group {@code OPENJIWEN_RDC_META}). The colon separator is a Nacos config
     * dataId valid character — the config API rejects {@code /}.
     *
     * @since 0.1.0 (2026)
     */
    public static class Meta {
        private String dataIdPrefix = "rdc-meta";

        private String group = "OPENJIWEN_RDC_META";

        public String getDataIdPrefix() {
            return dataIdPrefix;
        }

        public void setDataIdPrefix(String dataIdPrefix) {
            this.dataIdPrefix = dataIdPrefix;
        }

        public String getGroup() {
            return group;
        }

        public void setGroup(String group) {
            this.group = group;
        }
    }
}

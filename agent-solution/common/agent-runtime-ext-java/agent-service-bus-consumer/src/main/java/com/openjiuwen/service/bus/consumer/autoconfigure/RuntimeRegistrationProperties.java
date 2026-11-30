/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.autoconfigure;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Access settings for the RDC unified API v2 face and the registration switch
 * (FEAT-048 L2 §5): the base url and bearer token are shared by the runtime
 * discovery client and the registration client; the nested registration group
 * keeps the legacy {@code openjiuwen.service.registry.registration.enabled}
 * key for the runtime-owned registration path.
 *
 * @since 2026-09-20
 */
@ConfigurationProperties("openjiuwen.service.registry")
public class RuntimeRegistrationProperties {
    private String baseUrl;

    private String token;

    private String tenantId;

    private final Registration registration = new Registration();

    /**
     * Returns the RDC unified API v2 base url.
     *
     * @return base url without a trailing slash, or {@code null} when unset
     */
    public String getBaseUrl() {
        return baseUrl;
    }

    /**
     * Configures the RDC unified API v2 base url.
     *
     * @param baseUrl base url, e.g. {@code http://rdc:8092}
     */
    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    /**
     * Returns the bearer token presented to the RDC unified API v2 face.
     *
     * @return bearer token, or {@code null} when unset
     */
    public String getToken() {
        return token;
    }

    /**
     * Configures the bearer token presented to the RDC unified API v2 face.
     *
     * @param token bearer token
     */
    public void setToken(String token) {
        this.token = token;
    }

    /**
     * Returns the tenant the runtime registers itself under.
     *
     * @return registration tenant, or {@code null} when unset
     */
    public String getTenantId() {
        return tenantId;
    }

    /**
     * Configures the tenant the runtime registers itself under; bus mode
     * additionally requires it to equal {@code agent-bus.tenant}.
     *
     * @param tenantId registration tenant
     */
    public void setTenantId(String tenantId) {
        this.tenantId = tenantId;
    }

    /**
     * Returns the registration switch group.
     *
     * @return registration group
     */
    public Registration getRegistration() {
        return registration;
    }

    /**
     * Registration switch and the published instance facts (FEAT-048 v2 A1).
     *
     * @since 2026-09-20
     */
    public static class Registration {
        private boolean enabled;

        private String address;

        private Integer port;

        private String endpointPath = "/a2a";

        private String contractVersion;

        private String cardSource;

        private String cardJson;

        /**
         * Returns whether the runtime owns its registration.
         *
         * @return registration ownership flag
         */
        public boolean isEnabled() {
            return enabled;
        }

        /**
         * Configures runtime-owned registration.
         *
         * @param enabled registration ownership flag
         */
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        /**
         * Returns the deployment-injected address registered with the RDC.
         *
         * @return address such as a Pod IP, never a URL
         */
        public String getAddress() {
            return address;
        }

        /**
         * Configures the deployment-injected address registered with the RDC.
         *
         * @param address address such as a Pod IP, never a URL
         */
        public void setAddress(String address) {
            this.address = address;
        }

        /**
         * Returns the real listening port registered with the RDC.
         *
         * @return port in [1, 65535], or {@code null} when unset
         */
        public Integer getPort() {
            return port;
        }

        /**
         * Configures the real listening port registered with the RDC.
         *
         * @param port port in [1, 65535]
         */
        public void setPort(Integer port) {
            this.port = port;
        }

        /**
         * Returns the JSON-RPC endpoint path of this instance.
         *
         * @return endpoint path, defaults to {@code /a2a}
         */
        public String getEndpointPath() {
            return endpointPath;
        }

        /**
         * Configures the JSON-RPC endpoint path of this instance.
         *
         * @param endpointPath absolute HTTP path
         */
        public void setEndpointPath(String endpointPath) {
            this.endpointPath = endpointPath;
        }

        /**
         * Returns the declared contract version.
         *
         * @return contract version
         */
        public String getContractVersion() {
            return contractVersion;
        }

        /**
         * Configures the declared contract version.
         *
         * @param contractVersion contract version
         */
        public void setContractVersion(String contractVersion) {
            this.contractVersion = contractVersion;
        }

        /**
         * Returns the required local card source marker.
         *
         * @return card source marker, must be {@code local} when registration is on
         */
        public String getCardSource() {
            return cardSource;
        }

        /**
         * Configures the card source marker; runtime registration requires
         * {@code local} because the complete Card JSON is supplied inline.
         *
         * @param cardSource card source marker
         */
        public void setCardSource(String cardSource) {
            this.cardSource = cardSource;
        }

        /**
         * Returns the complete runtime Agent Card JSON to publish.
         *
         * @return card JSON text
         */
        public String getCardJson() {
            return cardJson;
        }

        /**
         * Configures the complete runtime Agent Card JSON to publish; the RDC
         * stores it byte-faithfully and requires {@code name} to equal the
         * registered agent id.
         *
         * @param cardJson card JSON text
         */
        public void setCardJson(String cardJson) {
            this.cardJson = cardJson;
        }
    }
}

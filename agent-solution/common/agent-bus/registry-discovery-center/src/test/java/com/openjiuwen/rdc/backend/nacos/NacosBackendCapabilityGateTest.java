/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * Static readiness-gate verification (FEAT-048 L2 §6.4): server-addr
 * multi-address normalization, tenant namespace mapping, meta placement
 * naming and credential handling all fail fast at bean creation.
 *
 * @since 0.1.0 (2026)
 */
class NacosBackendCapabilityGateTest {
    @Test
    void normalizes_a_multi_address_server_list() {
        NacosBackendProperties properties = properties();
        properties.setServerAddr("127.0.0.2:8848, 127.0.0.1:8848,127.0.0.2:8848");

        NacosBackendCapabilityGate.ResolvedNacosConfig resolved =
                NacosBackendCapabilityGate.verify(properties);

        assertThat(resolved.serverAddr()).isEqualTo("127.0.0.2:8848,127.0.0.1:8848");
    }

    @Test
    void rejects_a_blank_server_addr() {
        NacosBackendProperties properties = properties();
        properties.setServerAddr("");

        assertThatThrownBy(() -> NacosBackendCapabilityGate.verify(properties))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("server-addr is required");
    }

    @Test
    void rejects_an_invalid_server_addr_segment() {
        NacosBackendProperties properties = properties();
        properties.setServerAddr("127.0.0.1:8848,not-a-host");

        assertThatThrownBy(() -> NacosBackendCapabilityGate.verify(properties))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected host:port");
    }

    @Test
    void identity_is_the_default_namespace_mapping() {
        NacosBackendCapabilityGate.ResolvedNacosConfig resolved =
                NacosBackendCapabilityGate.verify(properties());

        assertThat(resolved.namespaceMapper().toNamespace("tenant-a")).isEqualTo("tenant-a");
    }

    @Test
    void template_mapping_resolves_the_tenant_placeholder() {
        NacosBackendProperties properties = properties();
        properties.setNamespaceMapping("template:rdc-{tenantId}");

        NacosBackendCapabilityGate.ResolvedNacosConfig resolved =
                NacosBackendCapabilityGate.verify(properties);

        assertThat(resolved.namespaceMapper().toNamespace("tenant-a")).isEqualTo("rdc-tenant-a");
    }

    @Test
    void rejects_a_template_without_the_tenant_placeholder() {
        NacosBackendProperties properties = properties();
        properties.setNamespaceMapping("template:rdc-{env}");

        assertThatThrownBy(() -> NacosBackendCapabilityGate.verify(properties))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("{tenantId}");
    }

    @Test
    void rejects_an_unknown_namespace_mapping() {
        NacosBackendProperties properties = properties();
        properties.setNamespaceMapping("per-region");

        assertThatThrownBy(() -> NacosBackendCapabilityGate.verify(properties))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("namespace-mapping");
    }

    @Test
    void accepts_the_l2_default_meta_placement() {
        NacosBackendCapabilityGate.ResolvedNacosConfig resolved =
                NacosBackendCapabilityGate.verify(properties());

        // defaults pass: rdc-meta + OPENJIWEN_RDC_META — no exception, config returned
        assertThat(resolved).isNotNull();
    }

    @Test
    void rejects_an_illegal_meta_dataid_prefix() {
        NacosBackendProperties properties = properties();
        properties.getMeta().setDataIdPrefix("rdc/meta");

        assertThatThrownBy(() -> NacosBackendCapabilityGate.verify(properties))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("data-id-prefix");
    }

    @Test
    void rejects_an_illegal_meta_group() {
        NacosBackendProperties properties = properties();
        properties.getMeta().setGroup("OPENJIWEN RDC META");

        assertThatThrownBy(() -> NacosBackendCapabilityGate.verify(properties))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("meta.group");
    }

    @Test
    void plaintext_credentials_pass_through_when_encryption_is_off() {
        NacosBackendProperties properties = properties();
        properties.setUsername("nacos");
        properties.setPassword("nacos-password");

        NacosBackendCapabilityGate.ResolvedNacosConfig resolved =
                NacosBackendCapabilityGate.verify(properties);

        assertThat(resolved.username()).isEqualTo("nacos");
        assertThat(resolved.password()).isEqualTo("nacos-password");
    }

    @Test
    void rejects_plaintext_credentials_when_encryption_is_required() {
        NacosBackendProperties properties = properties();
        properties.setCredentialsEncrypted(true);
        properties.setUsername("nacos");
        properties.setPassword("plain-password");

        assertThatThrownBy(() -> NacosBackendCapabilityGate.verify(properties))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("value redacted");
    }

    @Test
    void decrypts_enc_wrapped_credentials() {
        String plain = "s3cret-password";
        String cipher = "ENC(" + java.util.Base64.getEncoder()
                .encodeToString(plain.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + ")";
        NacosBackendProperties properties = properties();
        properties.setCredentialsEncrypted(true);
        properties.setPassword(cipher);

        NacosBackendCapabilityGate.ResolvedNacosConfig resolved =
                NacosBackendCapabilityGate.verify(properties);

        assertThat(resolved.password()).isEqualTo(plain);
    }

    @Test
    void rejects_a_broken_enc_payload_without_leaking_the_value() {
        NacosBackendProperties properties = properties();
        properties.setPassword("ENC(%%%not-base64%%%)");

        assertThatThrownBy(() -> NacosBackendCapabilityGate.verify(properties))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("value redacted");
    }

    private static NacosBackendProperties properties() {
        NacosBackendProperties properties = new NacosBackendProperties();
        properties.setServerAddr("127.0.0.1:8848");
        return properties;
    }
}

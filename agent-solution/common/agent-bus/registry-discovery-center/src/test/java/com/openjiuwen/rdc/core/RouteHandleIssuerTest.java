/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Unit tests for the opaque route-handle issuer (FEAT-048 L2 §3.3): HMAC
 * roundtrip, tamper rejection, and legacy-format rejection.
 *
 * @since 0.1.0 (2026)
 */
class RouteHandleIssuerTest {
    private static final String SECRET = "unit-test-route-handle-secret-0001";

    private static RegistryBackend.BackendInstance instance(String serviceId, String instanceId, String routeKey,
            String contractVersion, String capabilityVersion) {
        return new RegistryBackend.BackendInstance(instanceId, serviceId, routeKey, 100, 10, null, null,
                contractVersion, capabilityVersion, "agent-1");
    }

    @Test
    void issued_handle_roundtrips_through_decode() {
        RouteHandleIssuer issuer = new RouteHandleIssuer(SECRET);

        String handle = issuer.issue("tenant-A", "agent-1",
                instance("svc-1", "i-abc", "/v1/query", "1.0.0", "2.0.0"));

        assertThat(handle).startsWith("rh1:");
        RouteHandleIssuer.HandlePayload payload = issuer.decode(handle);
        assertThat(payload.tenantId()).isEqualTo("tenant-A");
        assertThat(payload.agentId()).isEqualTo("agent-1");
        assertThat(payload.serviceId()).isEqualTo("svc-1");
        assertThat(payload.instanceId()).isEqualTo("i-abc");
        assertThat(payload.routeKey()).isEqualTo("/v1/query");
        assertThat(payload.contractVersion()).isEqualTo("1.0.0");
        assertThat(payload.capabilityVersion()).isEqualTo("2.0.0");
    }

    @Test
    void different_secret_fails_signature_verification() {
        RouteHandleIssuer issuer = new RouteHandleIssuer(SECRET);
        RouteHandleIssuer foreign = new RouteHandleIssuer("unit-test-route-handle-secret-0002");

        String handle = issuer.issue("tenant-A", "agent-1",
                instance("svc-1", "i-abc", "/v1/query", "1.0.0", "2.0.0"));

        assertThatThrownBy(() -> foreign.decode(handle))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("signature");
    }

    @Test
    void tampered_payload_fails_signature_verification() {
        RouteHandleIssuer issuer = new RouteHandleIssuer(SECRET);
        String handle = issuer.issue("tenant-A", "agent-1",
                instance("svc-1", "i-abc", "/v1/query", "1.0.0", "2.0.0"));
        String tampered = handle.substring(0, handle.length() - 4) + "AAAA";

        assertThatThrownBy(() -> issuer.decode(tampered)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void legacy_and_malformed_formats_are_rejected() {
        RouteHandleIssuer issuer = new RouteHandleIssuer(SECRET);

        assertThatThrownBy(() -> issuer.decode("v2:some-legacy-handle"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("rh1");
        assertThatThrownBy(() -> issuer.decode("rh1:not-base64!!.$$"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> issuer.decode(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t", "\r\n", "\u2003"})
    void missing_or_blank_secret_is_rejected(String secret) {
        assertThatThrownBy(() -> new RouteHandleIssuer(secret))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("openjiuwen.registry.route-handle-secret")
                .hasMessageContaining("RDC_ROUTE_HANDLE_SECRET");
    }

    @ParameterizedTest
    @ValueSource(strings = {"openjiuwen-rdc-route-handle-dev-secret",
            "  openjiuwen-rdc-route-handle-dev-secret\t", "\u2003openjiuwen-rdc-route-handle-dev-secret\u2003"})
    void public_development_secret_is_rejected(String secret) {
        assertThatThrownBy(() -> new RouteHandleIssuer(secret))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("public development secret");
    }

    @ParameterizedTest
    @ValueSource(strings = {"a", "unit-test-secret",
            "0123456789abcdef0123456789abcde", "  0123456789abcdef0123456789abcde  "})
    void short_or_padded_short_secret_is_rejected(String secret) {
        assertThatThrownBy(() -> new RouteHandleIssuer(secret))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 32 characters");
    }

    @Test
    void exactly_32_characters_are_accepted_without_changing_key_material() {
        RouteHandleIssuer issuer = new RouteHandleIssuer("0123456789abcdef0123456789abcdef");
        RouteHandleIssuer padded = new RouteHandleIssuer(" 0123456789abcdef0123456789abcdef ");
        String handle = issuer.issue("tenant-A", "agent-1",
                instance("svc-1", "i-abc", "/rk", "1.0.0", "1.0.0"));

        assertThat(issuer.decode(handle).instanceId()).isEqualTo("i-abc");
        assertThatThrownBy(() -> padded.decode(handle))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("signature");
    }

    @Test
    void configured_secret_rejects_handles_signed_with_legacy_dev_default() {
        RouteHandleIssuer issuer = new RouteHandleIssuer(SECRET);
        // Legacy fixture signed with SHA-256(public dev secret), then HMAC-SHA256 truncated to 16 bytes.
        String handle = "rh1:eyJ0ZW5hbnRJZCI6InRlbmFudC1BIiwiYWdlbnRJZCI6ImFnZW50LTEiLCJzZXJ2aWNlSWQiOiJzdmMtMSIs"
                + "Imluc3RhbmNlSWQiOiJpLWFiYyIsInJvdXRlS2V5IjoiL3JrIiwiY29udHJhY3RWZXJzaW9uIjoiMS4wLjAiLCJjYXBh"
                + "YmlsaXR5VmVyc2lvbiI6IjEuMC4wIn0.fDMYcxm3gNZnM-BvoHoh4A";

        assertThatThrownBy(() -> issuer.decode(handle))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("signature");
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Server-side route-handle issuer (FEAT-048 L2 §3.3): the unified v2 handle
 * is an opaque, HMAC-signed, base64url-encoded payload —
 * {@code "rh1:" + base64url(json) + "." + base64url(hmac-sha256(payload))}.
 * Encoding and decoding happen only inside the server; the tenant identity
 * participates in the payload so D4 compares it against the caller's
 * {@code X-Tenant-ID} (mismatch → 403 TENANT_MISMATCH, audited). The legacy
 * client-side handle formats ({@code v2:} pass-through / v3 local decode)
 * are incompatible by design — they fail the prefix check and never resolve.
 *
 * @since 0.1.0 (2026)
 */
public final class RouteHandleIssuer {
    /**
     * Handle format marker; anything without this prefix is rejected as
     * malformed (including the retired {@code v2:} / v3 client formats).
     */
    public static final String PREFIX = "rh1:";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String SEPARATOR = ".";

    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private static final int SIGNATURE_BYTES = 16;

    private static final int MIN_SECRET_LENGTH = 32;

    // Public in historical releases: retained only to reject its reuse as signing key material.
    private static final String REJECTED_DEV_SECRET = "openjiuwen-rdc-route-handle-dev-secret";

    private final byte[] secret;

    /**
     * Builds the issuer with an explicit signing secret.
     *
     * @param secret the private random HMAC secret, at least 32 characters excluding surrounding whitespace
     * @throws IllegalStateException when the secret is missing, blank, too short or the public development secret
     */
    public RouteHandleIssuer(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("openjiuwen.registry.route-handle-secret must be configured "
                    + "(set RDC_ROUTE_HANDLE_SECRET; blank secrets would allow route handle forgery)");
        }
        String stripped = secret.strip();
        if (REJECTED_DEV_SECRET.equals(stripped)) {
            throw new IllegalStateException("openjiuwen.registry.route-handle-secret must not reuse the "
                    + "public development secret; configure a private random signing secret");
        }
        if (stripped.length() < MIN_SECRET_LENGTH) {
            throw new IllegalStateException("openjiuwen.registry.route-handle-secret must contain "
                    + "at least 32 characters excluding surrounding whitespace; "
                    + "configure a private random signing secret");
        }
        this.secret = sha256(secret);
    }

    /**
     * Issues an opaque handle for one instance.
     *
     * @param tenantId the tenant participating in the encoding
     * @param agentId the agent identifier
     * @param instance the backend instance row carrying the routing attributes
     * @return the opaque handle, never null
     */
    public String issue(String tenantId, String agentId, RegistryBackend.BackendInstance instance) {
        try {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("tenantId", tenantId);
            node.put("agentId", agentId);
            node.put("serviceId", instance.serviceId());
            node.put("instanceId", instance.instanceId());
            node.put("routeKey", instance.routeKey());
            node.put("contractVersion", instance.contractVersion());
            node.put("capabilityVersion", instance.capabilityVersion());
            byte[] payload = MAPPER.writeValueAsBytes(node);
            return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(payload) + SEPARATOR
                    + Base64.getUrlEncoder().withoutPadding().encodeToString(sign(payload));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to encode the route handle payload", e);
        }
    }

    /**
     * Decodes and verifies a handle produced by {@link #issue}. Handles of
     * any other format — legacy {@code v2:}, v3 local-decode, or tampered
     * payloads — are rejected as malformed.
     *
     * @param handle the opaque handle from a D1 answer
     * @return the decoded payload, never null
     * @throws IllegalArgumentException when the handle is malformed, has an
     *         unknown prefix, fails the signature check, or misses fields
     */
    public HandlePayload decode(String handle) {
        if (handle == null || !handle.startsWith(PREFIX)) {
            throw new IllegalArgumentException("route handle is not a unified v2 handle (rh1: prefix required)");
        }
        String body = handle.substring(PREFIX.length());
        int split = body.indexOf(SEPARATOR);
        if (split <= 0 || split == body.length() - 1) {
            throw new IllegalArgumentException("route handle payload/signature separator is missing");
        }
        byte[] payload = decodeSegment(body.substring(0, split), "payload");
        byte[] signature = decodeSegment(body.substring(split + 1), "signature");
        if (!MessageDigest.isEqual(sign(payload), signature)) {
            throw new IllegalArgumentException("route handle signature verification failed");
        }
        return parsePayload(payload);
    }

    private HandlePayload parsePayload(byte[] payload) {
        JsonNode node;
        try {
            node = MAPPER.readTree(payload);
        } catch (IOException e) {
            throw new IllegalArgumentException("route handle payload is not valid JSON", e);
        }
        return new HandlePayload(
                requireText(node, "tenantId"),
                requireText(node, "agentId"),
                requireText(node, "serviceId"),
                requireText(node, "instanceId"),
                requireText(node, "routeKey"),
                requireText(node, "contractVersion"),
                requireText(node, "capabilityVersion"));
    }

    private byte[] sign(byte[] payload) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret, HMAC_ALGORITHM));
            byte[] full = mac.doFinal(payload);
            byte[] truncated = new byte[SIGNATURE_BYTES];
            System.arraycopy(full, 0, truncated, 0, SIGNATURE_BYTES);
            return truncated;
        } catch (NoSuchAlgorithmException | java.security.InvalidKeyException e) {
            throw new IllegalStateException("HMAC-SHA256 signing is unavailable on this platform", e);
        }
    }

    private static byte[] decodeSegment(String segment, String name) {
        try {
            return Base64.getUrlDecoder().decode(segment);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("route handle " + name + " is not valid base64url", e);
        }
    }

    private static String requireText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException("route handle payload misses required field: " + field);
        }
        return value.asText();
    }

    private static byte[] sha256(String input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 digest is unavailable on this platform", e);
        }
    }

    /**
     * Decoded handle payload; the tenant field is compared against the
     * caller's {@code X-Tenant-ID} before any lookup runs.
     *
     * @param tenantId the tenant encoded in the handle
     * @param agentId the agent encoded in the handle
     * @param serviceId the service encoded in the handle
     * @param instanceId the instance encoded in the handle
     * @param routeKey the route key encoded in the handle
     * @param contractVersion the contract version encoded in the handle
     * @param capabilityVersion the capability version encoded in the handle
     */
    public record HandlePayload(String tenantId, String agentId, String serviceId, String instanceId,
            String routeKey, String contractVersion, String capabilityVersion) {
        // 仅规范构造器，无额外成员。
    }
}

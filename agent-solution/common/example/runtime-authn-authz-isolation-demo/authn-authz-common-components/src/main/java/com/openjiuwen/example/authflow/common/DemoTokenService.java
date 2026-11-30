/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.authflow.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Signs and verifies the demo's OAuth-style tokens.
 *
 * <p>Format is {@code base64url(payload).base64url(hmac-sha256)} with a payload of
 * {@code sub / type / tenant / space / exp}. The token carries identity only, never roles:
 * authorization looks roles up in {@link DemoUsers} at decision time.</p>
 *
 * <p>DEMO ONLY: the secret is compiled in and the issuer is in-process. A real deployment
 * verifies tokens from an institutional OAuth provider.</p>
 *
 * @since 2026-10-21
 */
public final class DemoTokenService {
    /** Token type for end users calling agent-a. */
    public static final String TYPE_USER = "user";

    /** Token type for the agent-a to agent-b service credential. */
    public static final String TYPE_SERVICE = "service";

    private static final byte[] SECRET = "authflow-demo-secret-do-not-copy".getBytes(StandardCharsets.UTF_8);
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    /**
     * Issues a user token for a known demo user.
     *
     * @param userId subject from user1..user10
     * @return signed token
     * @throws IllegalArgumentException when the subject is unknown
     */
    public String issueUserToken(String userId) {
        DemoUsers.DemoUser user = DemoUsers.of(userId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown demo user: " + userId));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", user.userId());
        payload.put("type", TYPE_USER);
        payload.put("tenant", user.tenantId());
        payload.put("space", user.spaceId());
        payload.put("exp", now() + 3600);
        return sign(payload);
    }

    /**
     * Issues the service token used by agent-a's outbound A2A calls.
     *
     * @param subject service identity, e.g. {@code agent-a}
     * @return signed token
     */
    public String issueServiceToken(String subject) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", subject);
        payload.put("type", TYPE_SERVICE);
        payload.put("exp", now() + 3600);
        return sign(payload);
    }

    /**
     * Verifies signature, expiry, user revocation and shape.
     *
     * @param token bearer token value without the {@code Bearer } prefix
     * @return claims; empty when the token fails verification (fail closed)
     */
    public Optional<Claims> verify(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        int separator = token.lastIndexOf('.');
        if (separator <= 0 || separator == token.length() - 1) {
            return Optional.empty();
        }
        String encodedPayload = token.substring(0, separator);
        String signature = token.substring(separator + 1);
        if (!MessageDigest.isEqual(urlDecode(signature), hmac(encodedPayload))) {
            return Optional.empty();
        }
        Map<String, Object> payload = parsePayload(encodedPayload);
        Object sub = payload.get("sub");
        Object type = payload.get("type");
        Object exp = payload.get("exp");
        if (!(sub instanceof String subject) || subject.isBlank()) {
            return Optional.empty();
        }
        if (!(type instanceof String tokenType) || tokenType.isBlank()) {
            return Optional.empty();
        }
        if (!(exp instanceof Number expiresAt) || expiresAt.longValue() < now()) {
            return Optional.empty();
        }
        if (TYPE_USER.equals(tokenType)) {
            Optional<DemoUsers.DemoUser> user = DemoUsers.of(subject)
                    .filter(knownUser -> !knownUser.revoked());
            if (user.isEmpty()) {
                return Optional.empty();
            }
        }
        return Optional.of(new Claims(subject, tokenType, text(payload.get("tenant")), text(payload.get("space")),
                expiresAt.longValue()));
    }

    private String sign(Map<String, Object> payload) {
        try {
            String encodedPayload = URL_ENCODER.encodeToString(
                    MAPPER.writeValueAsBytes(payload));
            return encodedPayload + "." + URL_ENCODER.encodeToString(hmac(encodedPayload));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Demo token signing failed", failure);
        }
    }

    private static byte[] hmac(String encodedPayload) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(SECRET, HMAC_ALGORITHM));
            return mac.doFinal(encodedPayload.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException | InvalidKeyException failure) {
            throw new IllegalStateException("Demo HMAC unavailable", failure);
        }
    }

    private static Map<String, Object> parsePayload(String encodedPayload) {
        try {
            return MAPPER.readValue(urlDecode(encodedPayload), Map.class);
        } catch (IOException failure) {
            return Map.of();
        }
    }

    private static byte[] urlDecode(String value) {
        try {
            return URL_DECODER.decode(value);
        } catch (IllegalArgumentException invalid) {
            return new byte[0];
        }
    }

    private static String text(Object value) {
        return value instanceof String text && !text.isBlank() ? text : "";
    }

    private static long now() {
        return System.currentTimeMillis() / 1000;
    }

    /** Verified token claims. */
    public record Claims(String sub, String type, String tenantId, String spaceId, long expiresAtEpochSeconds) {
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Server-side instance identifier derivation (FEAT-048 L2 §3.3):
 * {@code i-{sha256(tenantId|agentId|address|port[|salt]) first-16-hex}}.
 * URL-path safe, reveals no physical address, and stable for the same
 * registration key across restarts — the property that makes A1 upsert
 * idempotent and keeps consumer candidate caches unbroken. Hash collisions
 * (probability negligible) are resolved by re-deriving with an increasing
 * salt, chosen by the registering backend.
 *
 * @since 0.1.0 (2026)
 */
public final class InstanceIdDeriver {
    private static final String PREFIX = "i-";

    private static final String SEPARATOR = "|";

    private static final int HEX_CHARS = 16;

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private InstanceIdDeriver() {
        throw new IllegalStateException("utility class");
    }

    /**
     * Derives the stable instance identifier for one registration key.
     *
     * @param tenantId the caller tenant
     * @param agentId the registered agent identifier
     * @param address the routing-fact address
     * @param port the real listening port
     * @return the derived identifier, {@code i-} plus 16 lowercase hex chars
     */
    public static String derive(String tenantId, String agentId, String address, int port) {
        return derive(tenantId, agentId, address, port, "");
    }

    /**
     * Derives the instance identifier with an explicit salt, used only on
     * the (probability-negligible) hash-collision re-derivation path.
     *
     * @param tenantId the caller tenant
     * @param agentId the registered agent identifier
     * @param address the routing-fact address
     * @param port the real listening port
     * @param salt the collision salt, empty for the base derivation
     * @return the derived identifier, {@code i-} plus 16 lowercase hex chars
     */
    public static String derive(String tenantId, String agentId, String address, int port, String salt) {
        String input = tenantId + SEPARATOR + agentId + SEPARATOR + address + SEPARATOR + port
                + (salt == null || salt.isEmpty() ? "" : SEPARATOR + salt);
        return PREFIX + hexPrefix(sha256(input));
    }

    private static byte[] sha256(String input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 digest is unavailable on this platform", e);
        }
    }

    private static String hexPrefix(byte[] digest) {
        StringBuilder hex = new StringBuilder(HEX_CHARS);
        for (int i = 0; i < HEX_CHARS / 2; i++) {
            hex.append(HEX[(digest[i] >> 4) & 0x0F]);
            hex.append(HEX[digest[i] & 0x0F]);
        }
        return hex.toString();
    }
}

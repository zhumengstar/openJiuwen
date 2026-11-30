/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Normalizes Nacos {@code server-addr} multi-address lists (FEAT-048 L2 §3.5
 * gate, moved up from agent-registry-nacos).
 *
 * @since 0.1.0 (2026)
 */
public final class NacosServerAddrNormalizer {
    private static final Pattern HOST_PORT = Pattern.compile(
            "^(?:\\[[0-9a-fA-F:]+\\]|[A-Za-z0-9._-]+):(\\d{1,5})$");

    private NacosServerAddrNormalizer() {
        throw new AssertionError("utility class");
    }

    /**
     * Normalizes a comma-separated address list.
     *
     * @param raw configured server-addr
     * @return canonical {@code host:port,host:port,...}
     * @throws IllegalArgumentException when empty or any segment invalid
     */
    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(
                    "openjiuwen.registry.nacos.server-addr is required "
                            + "(comma-separated host:port list for cluster mode)");
        }
        String[] parts = raw.split(",");
        Set<String> unique = new LinkedHashSet<>();
        List<String> ordered = new ArrayList<>();
        for (String part : parts) {
            String segment = part.trim();
            if (segment.isEmpty()) {
                continue;
            }
            validateSegment(segment);
            String key = segment.toLowerCase(Locale.ROOT);
            if (unique.add(key)) {
                ordered.add(segment);
            }
        }
        if (ordered.isEmpty()) {
            throw new IllegalArgumentException(
                    "openjiuwen.registry.nacos.server-addr has no valid host:port entries");
        }
        return String.join(",", ordered);
    }

    private static void validateSegment(String segment) {
        if (!HOST_PORT.matcher(segment).matches()) {
            throw new IllegalArgumentException(
                    "Invalid Nacos server-addr entry '" + segment
                            + "' — expected host:port (IPv6 as [addr]:port); "
                            + "multi-address example: 127.0.0.1:8848,127.0.0.2:8848");
        }
        int colon = segment.lastIndexOf(':');
        int port = Integer.parseInt(segment.substring(colon + 1));
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid Nacos server-addr port in '" + segment + "'");
        }
    }
}

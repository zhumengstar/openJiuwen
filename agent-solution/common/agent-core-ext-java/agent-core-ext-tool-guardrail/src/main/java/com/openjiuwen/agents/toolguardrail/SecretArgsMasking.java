/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Masks secret-like tool arguments (passwords, keys, tokens) in copies shown to users: permission prompt text and
 * tool-call events. The arguments the tool actually receives are not touched.
 *
 * @since 0.1.3
 */
public final class SecretArgsMasking {
    /** Replacement value. */
    public static final String MASK = "***";

    private static final Set<String> SECRET_KEYS = Set.of("password", "passwd", "pwd", "secret", "apikey",
            "accesstoken", "token", "privatekey");

    /** {@code key=value} pairs as printed in permission prompts ("Arguments: {type=pg, password=x}"). */
    private static final Pattern INLINE_SECRET = Pattern.compile(
            "(?i)\\b(password|passwd|pwd|secret|api_?key|access_?token|private_?key)=([^,}\\n]*)");

    private SecretArgsMasking() {
    }

    /**
     * Masks {@code key=value} secrets in text.
     *
     * @param text text (may be null)
     * @return masked text
     */
    public static String maskText(final String text) {
        return text == null || text.isEmpty() ? text : INLINE_SECRET.matcher(text).replaceAll("$1=" + MASK);
    }

    /**
     * Returns a copy of the arguments with secret-like keys masked (maps and lists recursively).
     *
     * @param value arguments
     * @return masked copy
     */
    public static Object maskArgs(final Object value) {
        if (value instanceof Map<?, ?> map) {
            return maskedMap(map);
        }
        if (value instanceof List<?> list) {
            return maskedList(list);
        }
        return value;
    }

    // keys become strings; a secret-like key with a non-null value gets MASK, other values go through maskArgs
    private static Map<String, Object> maskedMap(final Map<?, ?> map) {
        Map<String, Object> masked = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Object item = entry.getValue();
            masked.put(key, isSecretKey(key) && item != null ? MASK : maskArgs(item));
        }
        return masked;
    }

    private static List<Object> maskedList(final List<?> list) {
        return list.stream().map(SecretArgsMasking::maskArgs).collect(Collectors.toCollection(ArrayList::new));
    }

    private static boolean isSecretKey(final String key) {
        return SECRET_KEYS.contains(key.toLowerCase(Locale.ROOT).replace("_", "").replace("-", ""));
    }
}

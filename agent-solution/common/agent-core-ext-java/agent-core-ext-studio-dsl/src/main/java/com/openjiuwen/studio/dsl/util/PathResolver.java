/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Dot-path lookup over nested maps (Studio userFields).
 *
 * <p>Studio boolExpression paths may also index lists ({@code group1[0].processResult},
 * Python-style negative indexes included); those segments are resolved here rather than
 * being treated as literal map keys.</p>
 *
 * @since 2026-08-17
 */
public final class PathResolver {
    private PathResolver() {}

    /**
     * Resolve a dotted path against a map.
     *
     * @param root root
     * @param path path (may contain {@code [n]} list indexes)
     * @return value when present
     */
    public static Optional<Object> get(Map<String, Object> root, String path) {
        if (root == null || path == null || path.isBlank()) {
            return Optional.empty();
        }
        Object cur = root;
        int index = 0;
        int length = path.length();
        while (index < length) {
            char ch = path.charAt(index);
            if (ch == '.') {
                index++;
                continue;
            }
            if (ch == '[') {
                int close = path.indexOf(']', index + 1);
                if (close < 0) {
                    return Optional.empty();
                }
                OptionalInt parsed = parseIndex(path.substring(index + 1, close));
                if (parsed.isEmpty() || !(cur instanceof List<?> list)) {
                    return Optional.empty();
                }
                int element = parsed.getAsInt();
                int resolved = element < 0 ? list.size() + element : element;
                if (resolved < 0 || resolved >= list.size()) {
                    return Optional.empty();
                }
                cur = list.get(resolved);
                index = close + 1;
                continue;
            }
            int start = index;
            while (index < length && path.charAt(index) != '.' && path.charAt(index) != '[') {
                index++;
            }
            String key = path.substring(start, index);
            if (!(cur instanceof Map<?, ?> map) || !map.containsKey(key)) {
                return Optional.empty();
            }
            cur = map.get(key);
        }
        return Optional.ofNullable(cur);
    }

    private static OptionalInt parseIndex(String raw) {
        if (raw == null) {
            return OptionalInt.empty();
        }
        String text = raw.trim();
        if (text.isEmpty()) {
            return OptionalInt.empty();
        }
        try {
            return OptionalInt.of(Integer.parseInt(text));
        } catch (NumberFormatException e) {
            return OptionalInt.empty();
        }
    }
}

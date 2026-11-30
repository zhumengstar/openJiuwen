/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch.store;

import java.util.Optional;

/**
 * Normalizes Studio export {@code ir_path} values into ObjectStore keys.
 *
 * @since 0.1.1
 */
public final class ObjectKeyNormalizer {
    /**
     * Creates a new ObjectKeyNormalizer instance.
     */
    private ObjectKeyNormalizer() {
        throw new AssertionError("no ObjectKeyNormalizer instances");
    }

    /**
     * to object key.
     *
     * @param irPathOrUri String value
     * @return {@code Optional<String>} result
     */
    public static Optional<String> toObjectKey(String irPathOrUri) {
        if (irPathOrUri == null) {
            return Optional.empty();
        }
        String s = irPathOrUri.trim();
        if (s.isEmpty()) {
            return Optional.of(s);
        }
        Optional<String> stripped = stripSchemePath(s, "obs://", 6);
        if (stripped.isPresent()) {
            s = stripped.get();
        }
        stripped = stripSchemePath(s, "s3://", 5);
        if (stripped.isPresent()) {
            s = stripped.get();
        }
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        return Optional.of(toForwardSlashes(s));
    }

    /**
     * strip scheme path.
     *
     * @param s String value
     * @param scheme String value
     * @param schemeLen int value
     * @return Optional<String> result
     */
    private static Optional<String> stripSchemePath(String s, String scheme, int schemeLen) {
        if (!s.regionMatches(true, 0, scheme, 0, schemeLen)) {
            return Optional.empty();
        }
        String rest = s.substring(schemeLen);
        int slash = rest.indexOf('/');
        if (slash < 0) {
            return Optional.of("");
        }
        return Optional.of(rest.substring(slash + 1));
    }

    /**
     * to forward slashes.
     *
     * @param s String value
     * @return String result
     */
    private static String toForwardSlashes(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            sb.append(c == '\\' ? '/' : c);
        }
        return sb.toString();
    }
}

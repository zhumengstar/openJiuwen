/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.util.Optional;

/**
 * Best-effort {@code ast.literal_eval} for FlowInput / Studio IR string inputs.
 *
 * <p>Accepts Python literals ({@code True}/{@code False}/{@code None}, single-quoted dicts). Rejects
 * JSON-only keywords {@code true}/{@code false}/{@code null} so behavior stays closer to CPython
 * {@code ast.literal_eval} than to Jackson JSON.
 *
 * @since 2026-09-29
 */
public final class PythonLiteralEval {
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    private PythonLiteralEval() {}

    /**
     * Evaluate a Python literal string.
     *
     * @param raw literal text
     * @return empty when the literal is {@code None}; otherwise the value (map/list/number/…)
     * @throws IllegalArgumentException when {@code raw} is not a valid Python literal
     */
    public static Optional<Object> evaluate(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Python literal is null");
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Python literal is blank");
        }
        if (containsBareJsonKeyword(trimmed)) {
            throw new IllegalArgumentException(
                    "FlowInput string inputs is not a valid Python literal: JSON keyword");
        }
        String normalized = normalizePythonKeywords(trimmed);
        normalized = singleQuotesToDoubleIfNeeded(normalized);
        try {
            Object parsed = MAPPER.readValue(normalized, Object.class);
            return Optional.ofNullable(parsed);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(
                    "FlowInput string inputs is not a valid Python literal: "
                            + e.getOriginalMessage(),
                    e);
        }
    }

    /**
     * Rewrite Python keyword spellings to their JSON equivalents. Only tokens outside string
     * literals are rewritten, so a value that merely spells {@code "True"} stays intact (same
     * escape-aware quote scan as {@link #containsBareJsonKeyword}).
     *
     * @param s literal text
     * @return text with JSON keyword spelling
     */
    private static String normalizePythonKeywords(String s) {
        StringBuilder normalized = new StringBuilder(s.length());
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escape = false;
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (escape) {
                escape = false;
            } else if ((inSingle || inDouble) && c == '\\') {
                escape = true;
            } else if (!inDouble && c == '\'') {
                inSingle = !inSingle;
            } else if (!inSingle && c == '"') {
                inDouble = !inDouble;
            } else {
                // 兜底:字符串字面量内部或未命中关键字的其余字符均不做改写,由链尾按原样追加
                Optional<String> jsonKeyword = !inSingle && !inDouble
                        ? jsonKeywordAt(s, i)
                        : Optional.empty();
                if (jsonKeyword.isPresent()) {
                    String keyword = jsonKeyword.get();
                    normalized.append(keyword);
                    i += keyword.length();
                    continue;
                }
            }
            normalized.append(c);
            i++;
        }
        return normalized.toString();
    }

    /**
     * JSON spelling of the Python keyword starting at {@code index}.
     *
     * @param s literal text
     * @param index position to inspect
     * @return JSON 拼写({@code true}/{@code false}/{@code null}),无关键字在此起始时返回空
     */
    private static Optional<String> jsonKeywordAt(String s, int index) {
        if (matchKeywordAt(s, index, "True")) {
            return Optional.of("true");
        }
        if (matchKeywordAt(s, index, "False")) {
            return Optional.of("false");
        }
        if (matchKeywordAt(s, index, "None")) {
            return Optional.of("null");
        }
        return Optional.empty();
    }

    private static String singleQuotesToDoubleIfNeeded(String s) {
        if (s.indexOf('"') >= 0) {
            return s;
        }
        return s.replace('\'', '"');
    }

    /**
     * True when a bare JSON keyword appears outside of quotes (ast.literal_eval would reject).
     *
     * @param s literal text to scan
     * @return true if bare {@code true}/{@code false}/{@code null} appears outside quotes
     */
    static boolean containsBareJsonKeyword(String s) {
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escape = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (escape) {
                escape = false;
                continue;
            }
            if (c == '\\' && (inSingle || inDouble)) {
                escape = true;
                continue;
            }
            if (!inDouble && c == '\'') {
                inSingle = !inSingle;
                continue;
            }
            if (!inSingle && c == '"') {
                inDouble = !inDouble;
                continue;
            }
            if (inSingle || inDouble) {
                continue;
            }
            if (matchKeywordAt(s, i, "true")
                    || matchKeywordAt(s, i, "false")
                    || matchKeywordAt(s, i, "null")) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchKeywordAt(String s, int i, String keyword) {
        int n = keyword.length();
        if (i + n > s.length()) {
            return false;
        }
        if (!s.regionMatches(i, keyword, 0, n)) {
            return false;
        }
        if (i > 0 && isIdentChar(s.charAt(i - 1))) {
            return false;
        }
        if (i + n < s.length() && isIdentChar(s.charAt(i + n))) {
            return false;
        }
        return true;
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }
}

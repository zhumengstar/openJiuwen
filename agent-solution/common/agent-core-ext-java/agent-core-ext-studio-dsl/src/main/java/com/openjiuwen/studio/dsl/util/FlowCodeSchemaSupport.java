/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * FlowCode schema coerce + CODE_BLACK_LIST (Python {@code flow_code.py}).
 *
 * <p>Default blacklist is non-empty when env/property is unset (defense-in-depth for local Python;
 * not a real sandbox — use {@code exec_env=sandbox} in production). Explicit {@code []} disables.
 *
 * <p>Deliberate hardening, not a parity gap: the Python oracle
 * ({@code agent_runtime/extension/workflow_node/flow_code.py:307-329}) reads
 * {@code CODE_BLACK_LIST} with an empty-list default, i.e. it blocks nothing unless the deployment
 * configures the list. Java applies {@link #DEFAULT_BLACKLIST} instead and says so in the rejection.
 *
 * @since 2026-08-25
 */
public final class FlowCodeSchemaSupport {
    /**
     * Applied when {@code CODE_BLACK_LIST} is unset / blank (runtime security hardening default).
     * Explicit {@code []} opts out.
     */
    static final List<String> DEFAULT_BLACKLIST =
            List.of(
                    "os.system",
                    "os.popen",
                    "os.exec",
                    "subprocess",
                    "eval(",
                    "exec(",
                    "__import__",
                    "importlib",
                    "ctypes",
                    "pickle.loads",
                    "socket.socket");

    private static final Pattern LIST_TOKEN =
            Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"|([^,\\s\\]]+)");

    private FlowCodeSchemaSupport() {}

    /**
     * checkBlacklist — env {@code CODE_BLACK_LIST} JSON array of forbidden substrings.
     *
     * @param nodeId nodeId
     * @param code code
     */
    public static void checkBlacklist(String nodeId, String code) {
        if (code == null || code.isBlank()) {
            return;
        }
        List<String> black = resolveBlacklist();
        if (black.isEmpty()) {
            return;
        }
        String compact = code.replaceAll("\\s+", "");
        String noLiterals = stripStringLiterals(compact);
        for (String kw : black) {
            if (kw == null || kw.isEmpty()) {
                continue;
            }
            String needle = kw.replaceAll("\\s+", "");
            if (compact.contains(needle) || noLiterals.contains(needle)) {
                throw new NodeExecutionException(
                        nodeId,
                        "jiuwen.code",
                        NodeCauseCode.NODE_INVOKE_FAILED,
                        kw + " is in the code black list (运行时安全加固默认名单, not a sandbox; override with the "
                                + "CODE_BLACK_LIST env or -DCODE_BLACK_LIST system property, "
                                + "CODE_BLACK_LIST='[]' disables the check)");
            }
        }
    }

    /**
     * Blacklist source: env {@code CODE_BLACK_LIST} wins, then the system property of the same name
     * (module convention, lets tests drive the contract); unset/blank → {@link #DEFAULT_BLACKLIST}.
     * A JSON array replaces the default wholesale, so {@code []} disables the check.
     *
     * @return resolved blacklist
     */
    static List<String> resolveBlacklist() {
        String raw = System.getenv("CODE_BLACK_LIST");
        if (raw == null || raw.isBlank()) {
            raw = System.getProperty("CODE_BLACK_LIST");
        }
        if (raw == null || raw.isBlank()) {
            return DEFAULT_BLACKLIST;
        }
        return parseStringArray(raw);
    }

    /**
     * Drop quoted string literals so {@code __import__("o"+"s")} still matches {@code __import__}.
     *
     * @param code compact source
     * @return code with string literals removed
     */
    static String stripStringLiterals(String code) {
        StringBuilder sb = new StringBuilder(code.length());
        int i = 0;
        while (i < code.length()) {
            char c = code.charAt(i);
            if (c == '"' || c == '\'') {
                i = skipQuotedLiteral(code, i);
                continue;
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    /**
     * Advance past a quoted string literal.
     *
     * @param code source
     * @param start index of opening quote
     * @return index after the closing quote (or end of string)
     */
    private static int skipQuotedLiteral(String code, int start) {
        char quote = code.charAt(start);
        int i = start + 1;
        while (i < code.length()) {
            char n = code.charAt(i++);
            if (n == '\\' && i < code.length()) {
                i++;
                continue;
            }
            if (n == quote) {
                break;
            }
        }
        return i;
    }

    /**
     * coerceInputs from IR userFields.inputs list or map schema.
     *
     * @param inputs inputs
     * @param configs node configs
     * @return result
     */
    public static Map<String, Object> coerceInputs(Map<String, Object> inputs, Map<String, Object> configs) {
        if (inputs == null) {
            return Map.of();
        }
        Object userFields = configs == null ? null : configs.get("userFields");
        List<Map<String, Object>> listSchema = listSchema(userFields, "inputs");
        if (!listSchema.isEmpty()) {
            return TypeCoercer.coerceByFieldList(inputs, listSchema, true);
        }
        Object schema = configs == null
                ? null
                : configs.getOrDefault("userFieldsSchema", configs.get("userFields"));
        if (schema instanceof Map<?, ?> m && !(m.containsKey("inputs") || m.containsKey("outputs"))) {
            Map<String, Object> sch = new LinkedHashMap<>();
            m.forEach((k, v) -> sch.put(String.valueOf(k), v));
            return TypeCoercer.coerceMap(inputs, sch);
        }
        return new LinkedHashMap<>(inputs);
    }

    /**
     * coerceOutputs from IR userFields.outputs list.
     *
     * @param outputs outputs
     * @param configs configs
     * @return result
     */
    public static Map<String, Object> coerceOutputs(Map<String, Object> outputs, Map<String, Object> configs) {
        if (outputs == null) {
            return Map.of();
        }
        Object userFields = configs == null ? null : configs.get("userFields");
        List<Map<String, Object>> listSchema = listSchema(userFields, "outputs");
        if (!listSchema.isEmpty()) {
            return TypeCoercer.coerceByFieldList(outputs, listSchema, false);
        }
        return new LinkedHashMap<>(outputs);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listSchema(Object userFields, String key) {
        if (!(userFields instanceof Map<?, ?> uf)) {
            return List.of();
        }
        Object list = uf.get(key);
        if (!(list instanceof List<?> raw) || raw.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : raw) {
            if (item instanceof Map<?, ?> m) {
                Map<String, Object> cast = new LinkedHashMap<>();
                m.forEach((k, v) -> cast.put(String.valueOf(k), v));
                out.add(cast);
            }
        }
        return out;
    }

    private static List<String> parseStringArray(String raw) {
        String s = raw.trim();
        if ("[]".equals(s) || s.isEmpty()) {
            return List.of();
        }
        if (!s.startsWith("[") || !s.endsWith("]")) {
            return List.of(s);
        }
        return parseBracketListTokens(s.substring(1, s.length() - 1).trim());
    }

    private static List<String> parseBracketListTokens(String inner) {
        if (inner.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        Matcher m = LIST_TOKEN.matcher(inner);
        while (m.find()) {
            appendMatchedToken(out, m);
        }
        return out;
    }

    private static void appendMatchedToken(List<String> out, Matcher m) {
        if (m.group(1) != null) {
            out.add(m.group(1).replace("\\\"", "\""));
            return;
        }
        if (m.group(2) != null) {
            out.add(m.group(2).trim());
        }
    }
}

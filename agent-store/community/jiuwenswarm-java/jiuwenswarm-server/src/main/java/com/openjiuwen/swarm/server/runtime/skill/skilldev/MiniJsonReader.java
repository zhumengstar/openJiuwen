/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal recursive JSON reader for {@code Map<String, Object>} /
 * {@code List<Object>} trees.
 *
 * <p>Stand-in for {@code ObjectMapper.readValue} until the
 * Jackson / fastjson dependency is wired into the SkillDev pipeline.
 * Supports only the subset of JSON the stage handlers need:
 * nested objects (Map), arrays (List), strings, numbers, booleans,
 * and {@code null} leaves. Unknown tokens are returned as their
 * {@code toString()} form.</p>
 *
 * @since 0.2.5
 */
public final class MiniJsonReader {

    private final String src;
    private int pos;

    private MiniJsonReader(String src) {
        this.src = src;
        this.pos = 0;
    }

    public static Object read(String json) {
        MiniJsonReader r = new MiniJsonReader(strip(json));
        r.skipWs();
        Object result = r.readValue();
        r.skipWs();
        if (r.pos < r.src.length()) {
            throw new IllegalArgumentException(
                    "Unexpected trailing chars at pos " + r.pos + ": " + r.src.substring(r.pos));
        }
        return result;
    }

    public static Map<String, Object> readObject(String json) {
        Object v = read(json);
        if (v instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) m;
            return typed;
        }
        return Map.of();
    }

    private static String strip(String s) {
        if (s == null) {
            return "";
        }
        return s.strip();
    }

    private void skipWs() {
        while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) {
            pos++;
        }
    }

    private Object readValue() {
        skipWs();
        if (pos >= src.length()) {
            return null;
        }
        char c = src.charAt(pos);
        if (c == '{') return readObject0();
        if (c == '[') return readArray0();
        if (c == '"') return readString0();
        if (c == 't' || c == 'f') return readBool();
        if (c == 'n') {
            if (src.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
        }
        return readNumberOrString();
    }

    private Map<String, Object> readObject0() {
        expect('{');
        Map<String, Object> m = new LinkedHashMap<>();
        skipWs();
        if (peek() == '}') {
            pos++;
            return m;
        }
        while (true) {
            skipWs();
            String key = readString0();
            skipWs();
            expect(':');
            Object value = readValue();
            m.put(key, value);
            skipWs();
            char c = peek();
            if (c == ',') {
                pos++;
                continue;
            }
            if (c == '}') {
                pos++;
                return m;
            }
            throw new IllegalArgumentException(
                    "Expected ',' or '}' at pos " + pos + ", got '" + c + "'");
        }
    }

    private List<Object> readArray0() {
        expect('[');
        List<Object> list = new ArrayList<>();
        skipWs();
        if (peek() == ']') {
            pos++;
            return list;
        }
        while (true) {
            Object value = readValue();
            list.add(value);
            skipWs();
            char c = peek();
            if (c == ',') {
                pos++;
                continue;
            }
            if (c == ']') {
                pos++;
                return list;
            }
            throw new IllegalArgumentException(
                    "Expected ',' or ']' at pos " + pos + ", got '" + c + "'");
        }
    }

    private String readString0() {
        if (peek() != '"') {
            throw new IllegalArgumentException(
                    "Expected '\"' at pos " + pos + ", got '" + peek() + "'");
        }
        pos++;
        StringBuilder sb = new StringBuilder();
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if (c == '"') {
                pos++;
                return sb.toString();
            }
            if (c == '\\') {
                pos++;
                if (pos >= src.length()) {
                    break;
                }
                char esc = src.charAt(pos);
                switch (esc) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> {
                        if (pos + 4 < src.length()) {
                            sb.append((char) Integer.parseInt(
                                    src.substring(pos + 1, pos + 5), 16));
                            pos += 4;
                        }
                    }
                    default -> sb.append(esc);
                }
                pos++;
            } else {
                sb.append(c);
                pos++;
            }
        }
        throw new IllegalArgumentException("Unterminated string at pos " + pos);
    }

    private Boolean readBool() {
        if (src.startsWith("true", pos)) {
            pos += 4;
            return Boolean.TRUE;
        }
        if (src.startsWith("false", pos)) {
            pos += 5;
            return Boolean.FALSE;
        }
        throw new IllegalArgumentException("Invalid bool at pos " + pos);
    }

    private Object readNumberOrString() {
        int start = pos;
        if (peek() == '-') {
            pos++;
        }
        while (pos < src.length() && "+-0123456789.eE".indexOf(src.charAt(pos)) >= 0) {
            pos++;
        }
        String token = src.substring(start, pos);
        if (token.isEmpty() || token.equals("-")) {
            // not a number; return as string (shouldn't happen in well-formed JSON)
            return token;
        }
        try {
            if (token.contains(".") || token.contains("e") || token.contains("E")) {
                return Double.parseDouble(token);
            }
            return Long.parseLong(token);
        } catch (NumberFormatException ex) {
            return token;
        }
    }

    private char peek() {
        return pos >= src.length() ? '\0' : src.charAt(pos);
    }

    private void expect(char c) {
        if (peek() != c) {
            throw new IllegalArgumentException(
                    "Expected '" + c + "' at pos " + pos + ", got '"
                            + (pos >= src.length() ? "EOF" : peek()) + "'");
        }
        pos++;
    }
}

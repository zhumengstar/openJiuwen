/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import java.util.List;
import java.util.Map;

/**
 * Minimal recursive JSON encoder for {@code Map<String, Object>} /
 * {@code List<Object>} trees.
 *
 * <p>Stand-in for {@code ObjectMapper.writeValueAsString} until the
 * Jackson / fastjson dependency is wired into the SkillDev pipeline
 * (or until the Java server picks a JSON library). Handles the
 * subset of JSON needed by the stage handlers: nested maps,
 * lists, strings, numbers, booleans, and {@code null} leaves.
 * Non-{@code String} / non-{@code Number} / non-{@code Boolean}
 * values fall through to {@code toString()}.</p>
 *
 * <p>The output is compact (no pretty-printing); the stage handlers
 * that need human-readable JSON do pretty-printing at the call site
 * by writing per-line key/value strings instead.</p>
 *
 * @since 0.2.5
 */
public final class JsonWriter {

    private JsonWriter() {
    }

    public static String toJson(Object value) {
        StringBuilder out = new StringBuilder();
        writeValue(out, value);
        return out.toString();
    }

    public static String toJsonPretty(Object value) {
        StringBuilder out = new StringBuilder();
        writeValuePretty(out, value, 0);
        return out.toString();
    }

    private static void writeValue(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof String s) {
            writeString(out, s);
        } else if (value instanceof Number || value instanceof Boolean) {
            out.append(value);
        } else if (value instanceof Map<?, ?> map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeString(out, String.valueOf(entry.getKey()));
                out.append(':');
                writeValue(out, entry.getValue());
            }
            out.append('}');
        } else if (value instanceof List<?> list) {
            out.append('[');
            boolean first = true;
            for (Object item : list) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeValue(out, item);
            }
            out.append(']');
        } else {
            writeString(out, value.toString());
        }
    }

    private static void writeValuePretty(StringBuilder out, Object value, int indent) {
        String pad = "  ".repeat(indent);
        String padNext = "  ".repeat(indent + 1);
        if (value == null) {
            out.append("null");
        } else if (value instanceof String s) {
            out.append(pad);
            writeString(out, s);
        } else if (value instanceof Number || value instanceof Boolean) {
            out.append(pad).append(value);
        } else if (value instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                out.append("{}");
                return;
            }
            out.append("{\n");
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    out.append(",\n");
                }
                first = false;
                out.append(padNext);
                writeString(out, String.valueOf(entry.getKey()));
                out.append(": ");
                Object v = entry.getValue();
                if (v instanceof Map<?, ?> || v instanceof List<?>) {
                    out.append("\n").append(padNext);
                    writeValuePretty(out, v, indent + 1);
                } else {
                    writeValue(out, v);
                }
            }
            out.append("\n").append(pad).append('}');
        } else if (value instanceof List<?> list) {
            if (list.isEmpty()) {
                out.append("[]");
                return;
            }
            out.append("[\n");
            boolean first = true;
            for (Object item : list) {
                if (!first) {
                    out.append(",\n");
                }
                first = false;
                if (item instanceof Map<?, ?> || item instanceof List<?>) {
                    writeValuePretty(out, item, indent + 1);
                } else {
                    out.append(padNext);
                    writeValue(out, item);
                }
            }
            out.append("\n").append(pad).append(']');
        } else {
            out.append(pad);
            writeString(out, value.toString());
        }
    }

    private static void writeString(StringBuilder out, String s) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }
}

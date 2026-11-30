package com.openjiuwen.swarm.common;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Helpers for WebSocket diagnostic logging.
 *
 * <p>Mirrors {@code jiuwenswarm/common/ws_diagnostics.py}.
 */
public final class WsDiagnostics {

    private WsDiagnostics() {
    }

    /**
     * Normalize an enum value to its wire value, or return the object as-is.
     */
    private static Object normalizeValue(Object value) {
        if (value instanceof Enum<?> e) {
            try {
                return e.getClass().getMethod("wire").invoke(e);
            } catch (Exception ex) {
                return e.name();
            }
        }
        return value;
    }

    /**
     * Extract close-frame info (code + reason) from a frame-like object.
     *
     * @param frame the close frame (may be {@code null})
     * @return a map with {@code code} and {@code reason}, or {@code null}
     */
    private static Map<String, Object> closeFrameInfo(Object frame) {
        if (frame == null) {
            return null;
        }
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("code", normalizeValue(getAttribute(frame, "code")));
        info.put("reason", getAttribute(frame, "reason"));
        return info;
    }

    /**
     * Return stable, version-tolerant fields for WebSocket-related exceptions.
     *
     * <p>Uses reflection to extract {@code rcvd}, {@code sent}, {@code code},
     * {@code reason} and {@code rcvd_then_sent} from arbitrary exception types
     * (e.g. {@code websockets.exceptions.ConnectionClosed}).
     *
     * @param exc the exception
     * @return a diagnostic map
     */
    public static Map<String, Object> describeWsException(Throwable exc) {
        Object rcvd = getAttribute(exc, "rcvd");
        Object sent = getAttribute(exc, "sent");
        Object closeCode = getAttribute(exc, "code");
        Object closeReason = getAttribute(exc, "reason");

        if (closeCode == null) {
            Object rcvdCode = rcvd != null ? getAttribute(rcvd, "code") : null;
            Object sentCode = sent != null ? getAttribute(sent, "code") : null;
            closeCode = rcvdCode != null ? rcvdCode : sentCode;
        }
        if (closeReason == null) {
            Object rcvdReason = rcvd != null ? getAttribute(rcvd, "reason") : null;
            Object sentReason = sent != null ? getAttribute(sent, "reason") : null;
            closeReason = rcvdReason != null ? rcvdReason : sentReason;
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("exc_type", exc.getClass().getSimpleName());
        result.put("message", exc.getMessage() == null ? "" : exc.getMessage());
        result.put("repr", exc.toString());
        result.put("close_code", normalizeValue(closeCode));
        result.put("close_reason", closeReason);
        result.put("rcvd", closeFrameInfo(rcvd));
        result.put("sent", closeFrameInfo(sent));
        result.put("rcvd_then_sent", getAttribute(exc, "rcvd_then_sent"));
        return result;
    }

    /**
     * Return best-effort connection fields without depending on a concrete ws class.
     *
     * @param ws the WebSocket object (may be {@code null})
     * @return a map with {@code ws_id}, {@code remote}, {@code local}, {@code ws_closed}, {@code ws_state}
     */
    public static Map<String, Object> describeWsPeer(Object ws) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (ws == null) {
            result.put("ws_id", null);
            result.put("remote", null);
            result.put("local", null);
            result.put("ws_closed", null);
            result.put("ws_state", null);
            return result;
        }
        result.put("ws_id", System.identityHashCode(ws));
        result.put("remote", getAttribute(ws, "remote_address"));
        result.put("local", getAttribute(ws, "local_address"));
        result.put("ws_closed", getAttribute(ws, "closed"));
        result.put("ws_state", getAttribute(ws, "state"));
        return result;
    }

    /**
     * Format diagnostic fields as stable {@code key=value} pairs for logs.
     *
     * @param parts  optional maps to merge in
     * @param fields additional key-value fields
     * @return a space-separated string of {@code key=value} pairs
     */
    @SafeVarargs
    public static String formatWsDiagnostics(Map<String, ?>[] parts, Map.Entry<String, ?>... fields) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (parts != null) {
            for (Map<String, ?> part : parts) {
                if (part != null) {
                    merged.putAll(part);
                }
            }
        }
        if (fields != null) {
            for (Map.Entry<String, ?> field : fields) {
                merged.put(field.getKey(), normalizeValue(field.getValue()));
            }
        }
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Map.Entry<String, Object> e : merged.entrySet()) {
            if (!first) sb.append(" ");
            sb.append(e.getKey()).append("=").append(String.valueOf(e.getValue()));
            first = false;
        }
        return sb.toString();
    }

    /**
     * Format diagnostic fields as stable {@code key=value} pairs for logs (varargs map merge).
     *
     * @param parts optional maps to merge in
     * @return a space-separated string of {@code key=value} pairs
     */
    @SafeVarargs
    public static String formatWsDiagnostics(Map<String, ?>... parts) {
        return formatWsDiagnostics(parts, new Map.Entry[0]);
    }

    private static Object getAttribute(Object obj, String field) {
        if (obj == null) {
            return null;
        }
        // Try exact field name first
        try {
            java.lang.reflect.Field f = obj.getClass().getDeclaredField(field);
            f.setAccessible(true);
            return f.get(obj);
        } catch (Exception e) {
            // fall through to getters
        }
        // Try direct getter: get<FieldName> (e.g. getRemote_address)
        for (String getterName : candidateGetterNames(field)) {
            try {
                return obj.getClass().getMethod(getterName).invoke(obj);
            } catch (Exception ex) {
                // try next candidate
            }
        }
        return null;
    }

    /**
     * Build candidate getter method names for a field, handling both
     * snake_case ({@code remote_address}) and camelCase ({@code remoteAddress}).
     */
    private static java.util.List<String> candidateGetterNames(String field) {
        java.util.List<String> names = new java.util.ArrayList<>();
        // Direct: getRemote_address (preserves underscores)
        names.add("get" + Character.toUpperCase(field.charAt(0)) + field.substring(1));
        // CamelCase: remote_address -> remoteAddress -> getRemoteAddress
        StringBuilder sb = new StringBuilder();
        boolean capitalizeNext = false;
        for (int i = 0; i < field.length(); i++) {
            char c = field.charAt(i);
            if (c == '_') {
                capitalizeNext = true;
            } else if (capitalizeNext) {
                sb.append(Character.toUpperCase(c));
                capitalizeNext = false;
            } else {
                sb.append(c);
            }
        }
        String camel = sb.toString();
        names.add("get" + Character.toUpperCase(camel.charAt(0)) + camel.substring(1));
        // Boolean is<FieldName> variant
        names.add("is" + Character.toUpperCase(field.charAt(0)) + field.substring(1));
        names.add("is" + Character.toUpperCase(camel.charAt(0)) + camel.substring(1));
        return names;
    }
}

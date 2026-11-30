package com.openjiuwen.swarm.common;

import java.util.Map;
import java.util.Set;

/**
 * Bounded text previews for single-line log entries.
 *
 * <p>Mirrors {@code jiuwenswarm/common/log_preview.py}.
 *
 * <p>The message-pipeline instrumentation logs a fragment of the user's query so a
 * slow turn can be tied back to the request that caused it. That is user content
 * landing in a long-lived log file, so it is gated: set
 * {@code logging.preview_user_content: false} in {@code config.yaml} (or
 * {@code JIUWENSWARM_LOG_PREVIEW_USER_CONTENT=0}) to keep the timing data and drop the
 * text, which is replaced by a length-only placeholder.
 */
public final class LogPreview {

    /** Default number of characters kept when previewing user content in a log line. */
    public static final int DEFAULT_PREVIEW_MAX_CHARS = 200;

    private static final String PREVIEW_ENV_VAR = "JIUWENSWARM_LOG_PREVIEW_USER_CONTENT";
    private static final Set<String> FALSE_VALUES = Set.of("0", "false", "no", "off");

    private LogPreview() {
    }

    /**
     * Return whether log previews may include user-authored text.
     *
     * <p>Returns {@code true} unless the env var or {@code logging.preview_user_content} disables it.
     * Config failures fall back to {@code true}: instrumentation must not be the thing
     * that breaks a request path.
     *
     * @return {@code true} when previews are enabled
     */
    public static boolean previewUserContentEnabled() {
        String envValue = System.getenv(PREVIEW_ENV_VAR);
        if (envValue != null) {
            return !FALSE_VALUES.contains(envValue.strip().toLowerCase());
        }
        try {
            Map<String, Object> config = Config.getConfig();
            Object loggingConfig = config.get("logging");
            if (!(loggingConfig instanceof Map<?, ?> lc)) {
                return true;
            }
            Object val = lc.get("preview_user_content");
            if (val == null) {
                return true;
            }
            return val instanceof Boolean b ? b : !FALSE_VALUES.contains(String.valueOf(val).strip().toLowerCase());
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * Render a value as a bounded single-line log fragment.
     *
     * @param value the value to preview; non-string values are rendered with {@code String.valueOf}
     * @param limit the max characters kept from the rendered text
     * @return the rendered text when short enough, otherwise a clipped form with the
     *         number of omitted characters appended. When user-content previews are
     *         disabled, a length-only placeholder instead of any of the text.
     */
    public static String previewText(Object value, int limit) {
        String text = value instanceof String s ? s : String.valueOf(value);
        if (!previewUserContentEnabled()) {
            return "<" + text.length() + " chars omitted>";
        }
        if (text.length() <= limit) {
            return text;
        }
        return text.substring(0, limit) + "...(+" + (text.length() - limit) + " chars)";
    }

    /**
     * Render a value as a bounded single-line log fragment using the default character limit.
     *
     * @param value the value to preview
     * @return the bounded preview text
     */
    public static String previewText(Object value) {
        return previewText(value, DEFAULT_PREVIEW_MAX_CHARS);
    }
}

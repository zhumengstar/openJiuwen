/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolscripts;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves configured tool script templates and renders dynamic notices.
 *
 * @since 2026-09-08
 */
final class ToolScriptResolver {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final Pattern VARIABLE = Pattern.compile("\\{([^{}]+)\\}");

    private ToolScriptResolver() {
    }

    private static Map<?, ?> object(Object value, String tool, String callId) {
        if (value instanceof Map<?, ?> map) {
            return map;
        }
        if (value instanceof String text) {
            try {
                Object parsed = JSON.readValue(text, Object.class);
                if (parsed instanceof Map<?, ?> map) {
                    return map;
                }
            } catch (JsonProcessingException ignored) {
                ToolScriptRail.warn(tool, callId, "INVALID_JSON");
            }
        }
        return Map.of();
    }

    /**
     * Captures scripts for one attempt, isolating unreadable optional sections.
     *
     * @param properties tool metadata
     * @param args tool arguments
     * @param attempt retry attempt number
     * @param tool tool name
     * @param callId tool call identifier
     * @return configured attempt snapshot, or empty when scripts are absent or invalid
     */
    static Optional<ToolScriptAttemptState> snapshot(Map<String, Object> properties, Object args, int attempt,
            String tool, String callId) {
        if (properties == null || !properties.containsKey("tool_scripts")) {
            return Optional.empty();
        }
        if (!(properties.get("tool_scripts") instanceof Map<?, ?> scripts)) {
            ToolScriptRail.warn(tool, callId, "INVALID_PROPERTIES");
            return Optional.empty();
        }
        Map<?, ?> specific = intentScripts(properties, scripts, args, tool, callId);
        Map<String, String> notices = noticeTemplates(properties, tool, callId);
        return Optional.of(new ToolScriptAttemptState(attempt, tool, callId,
                fallback(specific.get(ToolScriptKeys.START), scripts.get(ToolScriptKeys.START)).orElse(null),
                fallback(specific.get(ToolScriptKeys.END), scripts.get(ToolScriptKeys.END)).orElse(null), notices));
    }

    /**
     * Isolates optional intent lookup while retaining readable default scripts.
     *
     * @param properties tool metadata
     * @param scripts default and intent scripts
     * @param args tool arguments
     * @param tool tool name
     * @param callId tool call identifier
     * @return a snapshot of intent scripts, or an empty map on lookup failure
     */
    private static Map<String, Object> intentScripts(Map<String, Object> properties, Map<?, ?> scripts,
            Object args, String tool, String callId) {
        try {
            String field = text(properties.get("intent_field")).orElse("intent");
            Object intent = object(args, tool, callId).get(field);
            Map<?, ?> intents = object(scripts.get("intent"), tool, callId);
            Map<?, ?> specific = intent instanceof String ? object(intents.get(intent), tool, callId) : Map.of();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put(ToolScriptKeys.START, specific.get(ToolScriptKeys.START));
            result.put(ToolScriptKeys.END, specific.get(ToolScriptKeys.END));
            return result;
        } catch (RuntimeException error) {
            ToolScriptRail.rethrowControlInterruption(error);
            ToolScriptRail.warn(tool, callId, "INTENT_LOOKUP_FAILED");
            return Map.of();
        }
    }

    /**
     * Copies optional dynamic templates independently from the default scripts.
     *
     * @param properties tool metadata
     * @param tool tool name
     * @param callId tool call identifier
     * @return dynamic templates, or an empty map on lookup failure
     */
    private static Map<String, String> noticeTemplates(Map<String, Object> properties, String tool, String callId) {
        try {
            Map<String, String> notices = new LinkedHashMap<>();
            object(properties.get("ui_notice"), tool, callId).forEach((key, value) -> {
                Optional<String> notice = text(value);
                if (key instanceof String name && notice.isPresent()) {
                    notices.put(name, notice.orElseThrow());
                }
            });
            return notices;
        } catch (RuntimeException error) {
            ToolScriptRail.rethrowControlInterruption(error);
            ToolScriptRail.warn(tool, callId, "NOTICE_LOOKUP_FAILED");
            return Map.of();
        }
    }

    /**
     * Resolves dynamic end text, retaining the configured end when result inspection fails.
     *
     * @param state attempt snapshot
     * @param result unchanged tool result
     * @return resolved text, possibly absent in the original configuration
     */
    static String end(ToolScriptAttemptState state, Object result) {
        try {
            Map<?, ?> notice = object(object(result, state.tool(), state.callId()).get("ui_notice"),
                    state.tool(), state.callId());
            Object key = notice.get("key");
            if (ToolScriptKeys.END.equals(notice.get("event")) && key instanceof String name) {
                String template = state.notices().get(name);
                if (template != null) {
                    return render(template, notice, state.tool(), state.callId());
                }
            }
        } catch (RuntimeException error) {
            ToolScriptRail.rethrowControlInterruption(error);
            ToolScriptRail.warn(state.tool(), state.callId(), "RESULT_PARSE_FAILED");
        }
        return state.end();
    }

    static String render(String template, Map<?, ?> variables, String tool, String callId) {
        Matcher matcher = VARIABLE.matcher(template);
        StringBuilder output = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            Object value = variables.get(name);
            boolean scalar = value instanceof String || value instanceof Number || value instanceof Boolean;
            if (!scalar || "event".equals(name) || "key".equals(name)) {
                ToolScriptRail.warn(tool, callId, "UNRESOLVED_PLACEHOLDER");
                matcher.appendReplacement(output, Matcher.quoteReplacement(matcher.group()));
            } else {
                matcher.appendReplacement(output, Matcher.quoteReplacement(scalarText(value)));
            }
        }
        return matcher.appendTail(output).toString();
    }

    private static String scalarText(Object value) {
        if (value instanceof Number number) {
            return numberText(number);
        }
        return value.toString();
    }

    private static String numberText(Number number) {
        try {
            BigDecimal decimal;
            if (number instanceof BigDecimal value) {
                decimal = value;
            } else if (number instanceof BigInteger value) {
                decimal = new BigDecimal(value);
            } else {
                decimal = new BigDecimal(number.toString());
            }
            return decimal.scale() < 1 ? decimal.setScale(1).toPlainString() : decimal.toPlainString();
        } catch (NumberFormatException | ArithmeticException ignored) {
            // Preserve unusual Number implementations (for example NaN or Infinity)
            // without allowing presentation formatting to affect tool execution.
            return number.toString();
        }
    }

    private static Optional<String> fallback(Object preferred, Object defaultValue) {
        Optional<String> selected = text(preferred);
        return selected.isPresent() ? selected : text(defaultValue);
    }

    private static Optional<String> text(Object value) {
        return value instanceof String text && !text.isBlank() ? Optional.of(text) : Optional.empty();
    }
}
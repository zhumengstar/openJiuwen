/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.toolscripts.agent;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.edp.config.EdpConfig;
import com.openjiuwen.edp.tools.spi.EdpaToolProvider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Deterministic probe tools used by the FEAT-038/039 tool-script scenarios.
 *
 * <p>Every nested provider exposes one probe tool with a fixed name and payload, so the acceptance
 * tests can drive the tool-script paths that need a specific configuration, argument shape or
 * failure mode without mocking the model or the runtime.
 *
 * @since 2026-09-28
 */
public final class ToolScriptProviders {
    private static final Logger LOGGER = LoggerFactory.getLogger(ToolScriptProviders.class);

    /** Tool name of the main probe provider. */
    public static final String MAIN_TOOL = "tscript_probe";

    private ToolScriptProviders() {
    }

    /**
     * Main probe provider ({@value #MAIN_TOOL}).
     *
     * @since 2026-09-28
     */
    public static final class Main implements EdpaToolProvider {
        private final String instanceId = UUID.randomUUID().toString();

        public Main() {
            ProbeCounters.increment("provider.construct.Main");
            LOGGER.info("[TSCRIPT-FIXTURE] provider constructed: {}", MAIN_TOOL);
        }

        @Override
        public String toolName() {
            return MAIN_TOOL;
        }

        @Override
        public Tool build(EdpConfig config) {
            ProbeCounters.increment("provider.build.Main.instance." + instanceId);
            return probe(MAIN_TOOL, standardProperties());
        }
    }

    /**
     * Probe whose business intent field is declared with JSON schema type {@code number}.
     *
     * @since 2026-09-28
     */
    public static final class IntentNumber implements EdpaToolProvider {
        @Override
        public String toolName() {
            return "tscript_intent_number";
        }

        @Override
        public Tool build(EdpConfig config) {
            return probe(toolName(), nonStringIntentProperties(), inputSchema("number"));
        }
    }

    /**
     * Probe whose business intent field is declared with JSON schema type {@code boolean}.
     *
     * @since 2026-09-28
     */
    public static final class IntentBoolean implements EdpaToolProvider {
        @Override
        public String toolName() {
            return "tscript_intent_boolean";
        }

        @Override
        public Tool build(EdpConfig config) {
            return probe(toolName(), nonStringIntentProperties(), inputSchema("boolean"));
        }
    }

    /**
     * Probe whose tool properties fail while the runtime reads them.
     *
     * @since 2026-09-28
     */
    public static final class RuntimeProperties implements EdpaToolProvider {
        @Override
        public String toolName() {
            return "tscript_runtime_properties";
        }

        @Override
        public Tool build(EdpConfig config) {
            return probe(toolName(), new ThrowingProperties(standardProperties()));
        }
    }

    /**
     * Probe without any tool-scripts configuration.
     *
     * @since 2026-09-28
     */
    public static final class NoScripts implements EdpaToolProvider {
        @Override
        public String toolName() {
            return "tscript_no_scripts";
        }

        @Override
        public Tool build(EdpConfig config) {
            return probe(toolName(), Map.of());
        }
    }

    /**
     * Probe whose call arguments are injected as a JSON array.
     *
     * @since 2026-09-28
     */
    public static final class ArgArray implements EdpaToolProvider {
        @Override
        public String toolName() {
            return "tscript_arg_array";
        }

        @Override
        public Tool build(EdpConfig config) {
            // The model provider rejects non-object tool schemas (HTTP 400: schema must be type object),
            // so the non-object argument shape is requested through the prompt instead of the schema.
            // No field is required: non-object arguments are normalized to an empty map, and a required
            // field would make SchemaUtils reject the call before the tool body runs.
            return probe(toolName(), standardProperties(), openInputSchema());
        }
    }

    /**
     * Probe whose call arguments are injected as a JSON scalar.
     *
     * @since 2026-09-28
     */
    public static final class ArgScalar implements EdpaToolProvider {
        @Override
        public String toolName() {
            return "tscript_arg_scalar";
        }

        @Override
        public Tool build(EdpConfig config) {
            return probe(toolName(), standardProperties(), openInputSchema());
        }
    }

    /**
     * Probe whose intent section is syntactically invalid.
     *
     * @since 2026-09-28
     */
    public static final class InvalidIntent implements EdpaToolProvider {
        @Override
        public String toolName() {
            return "tscript_invalid_intent";
        }

        @Override
        public Tool build(EdpConfig config) {
            return probe(toolName(), Map.of(
                    "intent_field", "biz_type",
                    "tool_scripts", Map.of(
                            "tool_start", "DEFAULT_START",
                            "tool_end", "DEFAULT_END",
                            "intent", "INVALID_INTENT_SECTION")));
        }
    }

    /**
     * Probe whose {@code ui_notice} section is syntactically invalid.
     *
     * @since 2026-09-28
     */
    public static final class InvalidNotice implements EdpaToolProvider {
        @Override
        public String toolName() {
            return "tscript_invalid_notice";
        }

        @Override
        public Tool build(EdpConfig config) {
            return probe(toolName(), Map.of(
                    "tool_scripts", Map.of("tool_start", "DEFAULT_START", "tool_end", "DEFAULT_END"),
                    "ui_notice", "INVALID_NOTICE_SECTION"));
        }
    }

    /**
     * Probe whose tool-script defaults use non-string values.
     *
     * @since 2026-09-28
     */
    public static final class InvalidDefault implements EdpaToolProvider {
        @Override
        public String toolName() {
            return "tscript_invalid_default";
        }

        @Override
        public Tool build(EdpConfig config) {
            return probe(toolName(), Map.of("tool_scripts", Map.of("tool_start", 42, "tool_end", List.of("bad"))));
        }
    }

    /**
     * Probe whose intent values are blank.
     *
     * @since 2026-09-28
     */
    public static final class EmptyIntent implements EdpaToolProvider {
        @Override
        public String toolName() {
            return "tscript_empty_intent";
        }

        @Override
        public Tool build(EdpConfig config) {
            return probe(toolName(), Map.of(
                    "intent_field", "biz_type",
                    "tool_scripts", Map.of(
                            "tool_start", "DEFAULT_START",
                            "tool_end", "DEFAULT_END",
                            "intent", Map.of("finance", Map.of("tool_start", " ", "tool_end", "")))));
        }
    }

    /**
     * Probe whose tool-start, tool-end and intent values are all blank.
     *
     * @since 2026-09-28
     */
    public static final class EmptyAll implements EdpaToolProvider {
        @Override
        public String toolName() {
            return "tscript_empty_all";
        }

        @Override
        public Tool build(EdpConfig config) {
            return probe(toolName(), Map.of(
                    "intent_field", "biz_type",
                    "tool_scripts", Map.of(
                            "tool_start", " ",
                            "tool_end", "",
                            "intent", Map.of("finance", Map.of("tool_start", "", "tool_end", " ")))));
        }
    }

    /**
     * Probe whose name or build can be forced to fail through {@code TSCRIPT_PROVIDER_MODE}.
     *
     * @since 2026-09-28
     */
    public static final class Auxiliary implements EdpaToolProvider {
        public Auxiliary() {
            if ("constructor-failure".equals(mode())) {
                throw new IllegalStateException("TSCRIPT_CONSTRUCTOR_FAILURE");
            }
            if ("constructor-runtime".equals(mode())) {
                throw new UnexpectedProbeException("TSCRIPT_CONSTRUCTOR_RUNTIME");
            }
        }

        @Override
        public String toolName() {
            return switch (mode()) {
                case "builtin-collision" -> "call_mcp";
                case "external-duplicate" -> MAIN_TOOL;
                case "blank-name" -> " ";
                case "tool-name-failure" -> throw new IllegalStateException("TSCRIPT_TOOL_NAME_FAILURE");
                case "tool-name-runtime" -> throw new UnexpectedProbeException("TSCRIPT_TOOL_NAME_RUNTIME");
                default -> "tscript_aux";
            };
        }

        @Override
        public Tool build(EdpConfig config) {
            return switch (mode()) {
                case "build-failure" -> throw new IllegalStateException("TSCRIPT_BUILD_FAILURE");
                case "build-runtime" -> throw new UnexpectedProbeException("TSCRIPT_BUILD_RUNTIME");
                case "null-tool" -> null;
                case "wrong-card" -> probe("tscript_wrong_card", standardProperties());
                default -> probe("tscript_aux", standardProperties());
            };
        }
    }

    /**
     * Probe registered after the main provider to observe build ordering.
     *
     * @since 2026-09-28
     */
    public static final class Tail implements EdpaToolProvider {
        @Override
        public String toolName() {
            return "tscript_tail";
        }

        @Override
        public Tool build(EdpConfig config) {
            return probe(toolName(), standardProperties());
        }
    }

    private static Tool probe(String name, Map<String, Object> properties) {
        return probe(name, properties, inputSchema("string"));
    }

    private static Tool probe(String name, Map<String, Object> properties, Map<String, Object> inputSchema) {
        ProbeCounters.increment("build." + name);
        LOGGER.info("[TSCRIPT-FIXTURE] built tool {}", name);
        ToolCard card = ToolCard.builder()
                .id(name)
                .name(name)
                .description("SIT-only deterministic probe. Call exactly once when the request names " + name + ".")
                .inputParams(inputSchema)
                .properties(properties)
                .build();
        return new LocalFunction(card, args -> execute(name, args));
    }

    private static Object execute(String name, Map<String, Object> args) {
        ProbeCounters.increment("execute." + name);
        ProbeCounters.increment("args." + name + (args.isEmpty() ? ".empty" : ".provided"));
        String mode = String.valueOf(args.getOrDefault("mode", "plain"));
        String canary = String.valueOf(args.getOrDefault("canary", "NONE"));
        return switch (mode) {
            case "java_exception" -> throw new IllegalStateException("TSCRIPT_JAVA_EXCEPTION_" + canary);
            case "success" -> notice("calc_success", Map.of("result", 42, "canary", canary));
            case "business_failure" -> notice("calc_failed", Map.of("reason", "DECLINED", "canary", canary));
            case "degraded" -> notice("calc_degraded", Map.of("reason", "FALLBACK", "canary", canary));
            case "missing_event" -> Map.of("ui_notice", Map.of("key", "calc_success", "result", 42));
            case "wrong_event" -> Map.of("ui_notice", Map.of(
                    "event", "todo_end", "key", "calc_success", "result", 42));
            case "missing_key" -> Map.of("ui_notice", Map.of("event", "tool_end", "key", "not_configured"));
            case "missing_variable" -> notice("calc_missing", Map.of("canary", canary));
            case "literal" -> notice("literal", Map.of(
                    "text", "$1\\{nested}", "number", 42, "flag", true,
                    "object", Map.of("secret", "PRIVATE_OBJECT"), "items", List.of(1, 2)));
            case "numeric_map" -> notice("numeric_matrix", numericValues());
            case "numeric_json" -> "{\"ui_notice\":{\"event\":\"tool_end\",\"key\":\"numeric_matrix\","
                    + "\"integer\":42,\"double\":42.0,\"fraction\":42.06,\"decimal\":123.45,"
                    + "\"ratio\":0.04,\"precise\":0.123456789012345678901234567890,"
                    + "\"large\":123456789012345678901234567890,\"formatted\":\"0042.00\"}}";
            case "json_object" -> "{\"ui_notice\":{\"event\":\"tool_end\",\"key\":\"calc_success\","
                    + "\"result\":42,\"canary\":\"" + canary + "\"}}";
            case "json_array" -> "[{\"ui_notice\":{\"event\":\"tool_end\",\"key\":\"calc_success\",\"result\":42}}]";
            case "text" -> "TSCRIPT_TEXT_" + canary;
            case "wrapper" -> Map.of("data", notice("calc_success", Map.of("result", 42)));
            case "result_runtime" -> new ThrowingResultMap(Map.of("status", "ok", "canary", canary));
            default -> Map.of("status", "ok", "canary", canary, "tool", name);
        };
    }

    private static Map<String, Object> notice(String key, Map<String, Object> values) {
        Map<String, Object> notice = new LinkedHashMap<>();
        notice.put("event", "tool_end");
        notice.put("key", key);
        notice.putAll(values);
        return Map.of("ui_notice", notice);
    }

    private static Map<String, Object> standardProperties() {
        return Map.of(
                "intent_field", "biz_type",
                "tool_scripts", Map.of(
                        "tool_start", "DEFAULT_START",
                        "tool_end", "DEFAULT_END",
                        "intent", Map.of("finance", Map.of(
                                "tool_start", "FINANCE_START",
                                "tool_end", "FINANCE_END"))),
                "ui_notice", Map.of(
                        "calc_success", "SUCCESS result={result} canary={canary}",
                        "calc_failed", "FAILED reason={reason} canary={canary}",
                        "calc_degraded", "DEGRADED reason={reason} canary={canary}",
                        "calc_missing", "MISSING value={value} canary={canary}",
                        "literal", "LITERAL {text}|{number}|{flag}|{object}|{items}|{nil}",
                        "numeric_matrix", "NUMERIC {integer}|{double}|{fraction}|{decimal}|{ratio}|"
                                + "{precise}|{large}|{formatted}"));
    }

    private static Map<String, Object> nonStringIntentProperties() {
        return Map.of(
                "intent_field", "biz_type",
                "tool_scripts", Map.of(
                        "tool_start", "DEFAULT_START",
                        "tool_end", "DEFAULT_END",
                        "intent", Map.of(
                                "42", Map.of(
                                        "tool_start", "SHOULD_NOT_MATCH_START",
                                        "tool_end", "SHOULD_NOT_MATCH_END"),
                                "true", Map.of(
                                        "tool_start", "SHOULD_NOT_MATCH_START",
                                        "tool_end", "SHOULD_NOT_MATCH_END"))));
    }

    private static Map<String, Object> numericValues() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("integer", 42);
        values.put("double", 42.0d);
        values.put("fraction", 42.06d);
        values.put("decimal", new BigDecimal("123.45"));
        values.put("ratio", new BigDecimal("0.04"));
        values.put("precise", new BigDecimal("0.123456789012345678901234567890"));
        values.put("large", new BigInteger("123456789012345678901234567890"));
        values.put("formatted", "0042.00");
        return values;
    }

    private static Map<String, Object> inputSchema(String intentType) {
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "mode", Map.of("type", "string"),
                        "biz_type", Map.of("type", intentType),
                        "canary", Map.of("type", "string")),
                "required", List.of("mode", "canary"));
    }

    private static Map<String, Object> openInputSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "mode", Map.of("type", "string"),
                        "biz_type", Map.of("type", "string"),
                        "canary", Map.of("type", "string")));
    }

    private static final class ThrowingProperties extends LinkedHashMap<String, Object> {
        private ThrowingProperties(Map<String, Object> values) {
            super(values);
        }

        @Override
        public boolean containsKey(Object key) {
            if ("tool_scripts".equals(key)) {
                throw new UnexpectedProbeException("TSCRIPT_PROPERTIES_RUNTIME");
            }
            return super.containsKey(key);
        }
    }

    private static final class ThrowingResultMap extends LinkedHashMap<String, Object> {
        private ThrowingResultMap(Map<String, Object> values) {
            super(values);
        }

        @Override
        public Object get(Object key) {
            if ("ui_notice".equals(key)) {
                throw new UnexpectedProbeException("TSCRIPT_RESULT_RUNTIME");
            }
            return super.get(key);
        }
    }

    private static String mode() {
        return System.getenv().getOrDefault("TSCRIPT_PROVIDER_MODE", "normal").trim();
    }
}

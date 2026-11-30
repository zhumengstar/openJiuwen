/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.agents.reactrails.toolkit.JsonSchemaSubsetValidator;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * structured_output 真实现——按调用方给定的 JSON Schema 校验并回显结构化
 * 输出（SDK/程序化消费面的结构保证件，契约对齐原版 StructuredOutputTool）。
 *
 * <p>校验走 core-ext {@link JsonSchemaSubsetValidator}（15 关键字子集），关键字覆盖面
 * 与不校验项以工具描述声明为准（模型可见面单源）。<b>已声明偏差</b>：全部违例拼进单条 error 消息（原版为
 * 逐字段 details 数组）；data 参数收任意 JSON 值（原版 inputSchema 声明 type:object，运行时未强制）。</p>
 *
 * @since 0.1.3
 */
public final class DaStructuredOutputTool extends Tool {
    /** 工具 id。 */
    public static final String TOOL_ID = "structured_output";

    /** 已声明关键字→值形态表（type 由名单检查承载、pattern 另加可编译
     * 检查——其余关键字的形态预检单源，与工具描述 Supported 清单对齐）。 */
    private static final Map<String, Class<?>> KEYWORD_SHAPES = Map.ofEntries(
            Map.entry("properties", Map.class),
            Map.entry("items", Map.class),
            Map.entry("required", List.class),
            Map.entry("enum", List.class),
            Map.entry("pattern", String.class),
            Map.entry("minimum", Number.class),
            Map.entry("maximum", Number.class),
            Map.entry("exclusiveMinimum", Number.class),
            Map.entry("exclusiveMaximum", Number.class),
            Map.entry("minLength", Number.class),
            Map.entry("maxLength", Number.class),
            Map.entry("minItems", Number.class),
            Map.entry("maxItems", Number.class),
            Map.entry("uniqueItems", Boolean.class));

    /** 长度/条数关键字（Ajv meta-schema 域＝非负整数——值级预检用）。 */
    private static final List<String> COUNT_BOUND_KEYWORDS = List.of(
            "minLength", "maxLength", "minItems", "maxItems");

    /**
     * 构造工具。
     */
    public DaStructuredOutputTool() {
        super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                .description("Generate structured output conforming to a JSON Schema. Provide both the "
                        + "schema and the data - the tool validates data against the schema and returns "
                        + "it on success, or a validation error so you can fix and retry. The schema must "
                        + "include a top-level type; type is a known name or an array of known names such as "
                        + "[\"string\",\"null\"] (unknown names are rejected). Schema values for items and "
                        + "properties must be objects (tuple arrays and boolean schemas are rejected). "
                        + "Supported: "
                        + "type, properties, required, items, enum, pattern, minimum, maximum, "
                        + "exclusiveMinimum/exclusiveMaximum, minLength/maxLength, minItems/maxItems, "
                        + "uniqueItems. NOT validated (ignored): multipleOf, format, "
                        + "oneOf/anyOf/allOf/not, additionalProperties, patternProperties, "
                        + "dependencies, $ref.")
                .inputParams(Map.of("type", "object",
                        "properties", Map.of(
                                "schema", Map.of("type", "object",
                                        "description", "JSON Schema the output must conform to. "
                                                + "Example: {\"type\":\"object\",\"properties\":"
                                                + "{\"name\":{\"type\":\"string\"}},"
                                                + "\"required\":[\"name\"]}"),
                                "data", Map.of("description", "The structured data to validate "
                                        + "and output, as a JSON value (object/array/...) matching the schema; "
                                        + "pass the value itself, not a JSON-encoded string")),
                        "required", List.of("schema", "data")))
                .build());
    }

    @Override
    public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
        Object schema = args.get("schema");
        Object data = args.get("data");
        if (!(schema instanceof Map<?, ?> rawSchema)) {
            return ToolOutput.builder().success(false)
                    .error("schema must be a valid JSON Schema object").build();
        }
        if (data == null) {
            return ToolOutput.builder().success(false).error("data is required").build();
        }
        Map<String, Object> typedSchema = asStringKeyMap(rawSchema);
        data = decodeJsonText(data, typedSchema);
        if (!isWellFormedSchema(typedSchema)) {
            return ToolOutput.builder().success(false)
                    .error("Schema compilation error: schema must have a 'type' key and "
                            + "well-formed values for declared keywords (known type names or arrays of them; "
                            + "object-form properties/items with object-valued property "
                            + "schemas; required a unique list of strings; enum a non-empty "
                            + "unique list; pattern a compilable string; minLength/maxLength/"
                            + "minItems/maxItems non-negative integers; minimum/maximum/"
                            + "exclusiveMinimum/exclusiveMaximum numbers; uniqueItems boolean)").build();
        }
        // 一次报全部违例（同时违反多条时不只报第一条）
        List<String> violations = JsonSchemaSubsetValidator.violations(data, typedSchema);
        if (violations.isEmpty()) {
            return ToolOutput.builder().success(true)
                    .data(Map.of("structured", true, "data", data)).build();
        }
        return ToolArgs.fail("Schema validation failed: " + String.join("; ", violations));
    }

    // 模型把 data 写成 JSON 文本时还原成值再校验（有的模型总把 data 传成字符串）
    static Object decodeJsonText(final Object data, final Map<String, Object> schema) {
        if (data instanceof String text && !"string".equals(schema.get("type"))
                && text.strip().matches("(?s)^[\\[{].*")) {
            return DaJson.parse(text.strip()).orElse(data);
        }
        return data;
    }

    /**
     * schema 形态预检（顶层 type 键在场且已声明支持的关键字值形态良好——
     * 畸形关键字漏检会被校验器静默跳过并照签 structured 保证）。
     *
     * @param schema 已按字符串键整理的 schema
     * @return 形态良好为 true
     */
    private static boolean isWellFormedSchema(final Map<String, Object> schema) {
        if (!JsonSchemaSubsetValidator.isKnownTypeSpec(schema.get("type"))) {
            return false;
        }
        return keywordsWellFormed(schema);
    }

    /**
     * 关键字值形态预检（递归——items 与 properties 的子 schema 同规则；
     * 子 schema 允许无 type 的合法 JSON Schema 形态，type 在场性仅顶层
     * 要求，故递归走本方法而非 {@link #isWellFormedSchema}）。形态之外
     * 另含值级校验（Ajv meta-schema 域：长度/条数＝非负整数、required＝
     * 唯一字符串数组、enum＝非空唯一数组——原版编译期即拒，本版预检同拒；
     * 显式 null 值视为形态不良——原版编译期拒 null，缺席才是合法不声明）。
     *
     * @param schema 已按字符串键整理的 schema
     * @return 关键字形态良好为 true
     */
    private static boolean keywordsWellFormed(final Map<String, Object> schema) {
        if (schema.containsKey("type") && !JsonSchemaSubsetValidator.isKnownTypeSpec(schema.get("type"))) {
            return false;
        }
        if (schema.get("pattern") instanceof String patternText
                && !JsonSchemaSubsetValidator.isCompilablePattern(patternText)) {
            return false;
        }
        for (Map.Entry<String, Class<?>> shape : KEYWORD_SHAPES.entrySet()) {
            // 在场即须形态良好（containsKey 区分显式 null 与缺席）
            if (schema.containsKey(shape.getKey())
                    && !shape.getValue().isInstance(schema.get(shape.getKey()))) {
                return false;
            }
        }
        for (String keyword : COUNT_BOUND_KEYWORDS) {
            Object bound = schema.get(keyword);
            if (bound instanceof Number n
                    && (!JsonSchemaSubsetValidator.isIntegralNumber(n) || n.doubleValue() < 0)) {
                return false;
            }
        }
        if (schema.get("required") instanceof List<?> requiredFields && !requiredWellFormed(requiredFields)) {
            return false;
        }
        if (schema.get("enum") instanceof List<?> allowed
                && (allowed.isEmpty() || !JsonSchemaSubsetValidator.isUnique(allowed))) {
            return false;
        }
        if (schema.get("items") instanceof Map<?, ?> items
                && !keywordsWellFormed(asStringKeyMap(items))) {
            return false;
        }
        if (schema.get("properties") instanceof Map<?, ?> properties) {
            for (Object value : properties.values()) {
                if (!(value instanceof Map<?, ?> prop)
                        || !keywordsWellFormed(asStringKeyMap(prop))) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * required 值预检（Ajv meta-schema：唯一字符串数组）。
     *
     * @param fields required 值
     * @return 全字符串且唯一为 true
     */
    private static boolean requiredWellFormed(final List<?> fields) {
        for (Object field : fields) {
            if (!(field instanceof String)) {
                return false;
            }
        }
        return JsonSchemaSubsetValidator.isUnique(fields);
    }

    private static Map<String, Object> asStringKeyMap(final Map<?, ?> raw) {
        Map<String, Object> typed = new HashMap<>();
        raw.forEach((key, value) -> typed.put(String.valueOf(key), value));
        return typed;
    }

    @Override
    public Iterator<Object> stream(final Map<String, Object> args, final Map<String, Object> kwargs) {
        return List.of(invoke(args, kwargs)).iterator();
    }
}

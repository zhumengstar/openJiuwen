/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntPredicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * JSON Schema 关键字子集校验器（自 DA 引擎迁入；校验能力最终归 core，宿主不自引第三方 schema 库）。
 * pattern 按 java.util.regex 方言编译，罕见构造的判定可能与原版 JS 引擎不同。
 *
 * <p>覆盖 15 个关键字：type / properties / required / items / enum / pattern / minimum / maximum /
 * exclusiveMinimum / exclusiveMaximum / minLength / maxLength / minItems / maxItems / uniqueItems；
 * 其余（multipleOf / format / oneOf / anyOf / allOf / not / additionalProperties / patternProperties /
 * dependencies / $ref）忽略。type 可为类型名或类型名数组（任一匹配即可）；未知类型名在本类恒真放行，
 * 调用方须先经 {@link #isKnownTypeSpec} 预检。</p>
 *
 * <p>数值语义对齐原版 Ajv 的 JS double：1、1L、1.0 同值，-0.0 与 0.0 同值，2^53 相邻整数经 double 折损同值；
 * 整值 double 与 BigInteger 满足 integer。NaN 仅程序化调用可达：相等面仅与 NaN 相等，数值界按 Double.compare
 * 序（NaN 视作最大）。minLength / maxLength 按 Unicode 码点计数。</p>
 *
 * <p>{@link #violations} 收集全部违例（最多 {@link #MAX_VIOLATIONS} 条），调用方据此一次报全。</p>
 *
 * @since 0.1.3
 */
public final class JsonSchemaSubsetValidator {
    /** {@link #violations} 最多收集的条数。 */
    public static final int MAX_VIOLATIONS = 20;

    // 受支持的类型名；typeName 取第一个匹配项，integer 须排在 number 之前
    private static final List<String> TYPE_NAMES =
            List.of("object", "array", "string", "integer", "number", "boolean", "null");

    private JsonSchemaSubsetValidator() {
    }

    /**
     * 数值界方向（关键字名＋比较符＋违例谓词单点承载）。
     */
    private enum Bound {
        /**
         * 下界。
         */
        MINIMUM("minimum", "<", c -> c < 0),

        /**
         * 上界。
         */
        MAXIMUM("maximum", ">", c -> c > 0),

        /**
         * 严格下界。
         */
        EXCLUSIVE_MINIMUM("exclusiveMinimum", "<=", c -> c <= 0),

        /**
         * 严格上界。
         */
        EXCLUSIVE_MAXIMUM("exclusiveMaximum", ">=", c -> c >= 0);

        private final String keyword;
        private final String operator;
        private final IntPredicate violated;

        Bound(final String keyword, final String operator, final IntPredicate violated) {
            this.keyword = keyword;
            this.operator = operator;
            this.violated = violated;
        }
    }

    /**
     * 收集全部违例（每条形如 "at /path: message"），最多 {@link #MAX_VIOLATIONS} 条。
     *
     * @param instance 待校验实例
     * @param schema JSON Schema 子集
     * @return 违例列表，满足时为空
     */
    public static List<String> violations(final Object instance, final Map<String, Object> schema) {
        List<String> sink = new ArrayList<>();
        check(instance, schema, "", sink);
        return Collections.unmodifiableList(sink);
    }

    private static void check(final Object instance, final Map<String, Object> schema, final String path,
            final List<String> sink) {
        if (schema == null || schema.isEmpty() || sink.size() >= MAX_VIOLATIONS) {
            return;
        }
        validateType(instance, schema.get("type"), path, sink);
        validateEnum(instance, schema.get("enum"), path, sink);
        if (instance instanceof String text) {
            validateString(text, schema, path, sink);
        }
        if (instance instanceof Number number) {
            validateNumber(number, schema, path, sink);
        }
        if (instance instanceof List<?> list) {
            validateArray(list, schema, path, sink);
        }
        if (instance instanceof Map<?, ?> map) {
            validateObject(map, schema, path, sink);
        }
    }

    private static void report(final List<String> sink, final String path, final String message) {
        if (sink.size() < MAX_VIOLATIONS) {
            sink.add("at " + path + ": " + message);
        }
    }

    private static void validateType(final Object instance, final Object typeSpec, final String path,
            final List<String> sink) {
        if (typeSpec instanceof String expected && !isTypeMatch(instance, expected)) {
            report(sink, path, "expected " + expected + " but was " + typeName(instance));
        }
        if (typeSpec instanceof List<?> expectedAny && !expectedAny.isEmpty()
                && expectedAny.stream().noneMatch(t -> isTypeMatch(instance, String.valueOf(t)))) {
            report(sink, path, "expected one of " + expectedAny + " but was " + typeName(instance));
        }
    }

    /**
     * 判定实例是否匹配 JSON Schema 类型声明。
     *
     * @param instance 待检实例
     * @param expected 期望类型名
     * @return 匹配为 true（未知类型名恒真，预检层已经 {@link #isKnownTypeName} 拒绝；
     *         新增类型名须同步 TYPE_NAMES）
     */
    private static boolean isTypeMatch(final Object instance, final String expected) {
        return switch (expected) {
            case "object" -> instance instanceof Map<?, ?>;
            case "array" -> instance instanceof List<?>;
            case "string" -> instance instanceof String;
            case "integer" -> isIntegralNumber(instance);
            case "number" -> instance instanceof Number;
            case "boolean" -> instance instanceof Boolean;
            case "null" -> instance == null;
            default -> true;
        };
    }

    /**
     * 判定类型名是否属于受支持的 7 类 JSON Schema 类型（形态预检用——
     * 未知类型名在校验器内恒真放行，须在预检层拒绝）。
     *
     * @param typeName 类型名
     * @return 受支持为 true
     */
    public static boolean isKnownTypeName(final String typeName) {
        return TYPE_NAMES.contains(typeName);
    }

    /**
     * 判定 type 关键字值形态：单个已知类型名，或由已知类型名组成的非空、不重复数组（形态预检用）。
     *
     * @param typeSpec type 关键字值
     * @return 形态良好为 true
     */
    public static boolean isKnownTypeSpec(final Object typeSpec) {
        if (typeSpec instanceof String name) {
            return isKnownTypeName(name);
        }
        return typeSpec instanceof List<?> names && !names.isEmpty() && isUnique(names)
                && names.stream().allMatch(n -> n instanceof String name && isKnownTypeName(name));
    }

    /**
     * 判定 pattern 关键字值是否为可编译正则（形态预检用——非法正则不应
     * 依赖数据形态才暴露：非字符串数据下 pattern 不编译、schema 照签）。
     *
     * @param patternText 正则文本
     * @return 可编译为 true
     */
    public static boolean isCompilablePattern(final String patternText) {
        try {
            Pattern.compile(patternText);
            return true;
        } catch (PatternSyntaxException ex) {
            return false;
        }
    }

    /**
     * 判定数值是否为整值（整型箱装或整值 double——对齐原版
     * Number.isInteger；供判型与预检两处消费）。
     *
     * @param value 待判数值
     * @return 整值为 true
     */
    public static boolean isIntegralNumber(final Object value) {
        if (value instanceof Integer || value instanceof Long || value instanceof Short
                || value instanceof Byte || value instanceof BigInteger) {
            return true;
        }
        return value instanceof Double d && Double.isFinite(d) && d == Math.floor(d);
    }

    private static void validateEnum(final Object instance, final Object enumSpec, final String path,
            final List<String> sink) {
        if (!(enumSpec instanceof List<?> allowed) || allowed.isEmpty()) {
            return;
        }
        for (Object candidate : allowed) {
            if (jsonValueEquals(candidate, instance)) {
                return;
            }
        }
        report(sink, path, "value not in enum " + allowed + " (got " + truncate(instance) + ")");
    }

    private static void validateString(final String text, final Map<String, Object> schema,
            final String path, final List<String> sink) {
        int length = text.codePointCount(0, text.length());
        Object minLength = schema.get("minLength");
        if (minLength instanceof Number min && compareCount(length, min) < 0) {
            report(sink, path, "string length " + length + " < minLength " + min);
        }
        Object maxLength = schema.get("maxLength");
        if (maxLength instanceof Number max && compareCount(length, max) > 0) {
            report(sink, path, "string length " + length + " > maxLength " + max);
        }
        Object patternSpec = schema.get("pattern");
        if (patternSpec instanceof String patternSpecText) {
            final Pattern compiled;
            try {
                compiled = Pattern.compile(patternSpecText);
            } catch (PatternSyntaxException ex) {
                report(sink, path, "invalid pattern \"" + patternSpecText + "\": " + ex.getMessage());
                return;
            }
            if (!compiled.matcher(text).find()) {
                report(sink, path, "string does not match pattern \"" + patternSpecText + "\"");
            }
        }
    }

    private static void validateNumber(final Number number, final Map<String, Object> schema,
            final String path, final List<String> sink) {
        for (Bound bound : Bound.values()) {
            checkBound(schema.get(bound.keyword), path, bound, number, sink);
        }
    }

    /**
     * 数值界检查（界缺席跳过；序由 {@link #compare} 给定，谓词入参为其
     * 结果）。
     *
     * @param spec 界关键字值
     * @param path 当前路径
     * @param bound 界方向
     * @param number 待检数值
     * @param sink 违例收集处
     */
    private static void checkBound(final Object spec, final String path, final Bound bound,
            final Number number, final List<String> sink) {
        if (!(spec instanceof Number limit)) {
            return;
        }
        if (bound.violated.test(compare(number, limit))) {
            report(sink, path, number + " " + bound.operator + " " + bound.keyword + " " + limit);
        }
    }

    private static void validateArray(final List<?> list, final Map<String, Object> schema,
            final String path, final List<String> sink) {
        Object minItems = schema.get("minItems");
        if (minItems instanceof Number min && compareCount(list.size(), min) < 0) {
            report(sink, path, "array size " + list.size() + " < minItems " + min);
        }
        Object maxItems = schema.get("maxItems");
        if (maxItems instanceof Number max && compareCount(list.size(), max) > 0) {
            report(sink, path, "array size " + list.size() + " > maxItems " + max);
        }
        if (Boolean.TRUE.equals(schema.get("uniqueItems")) && !isUnique(list)) {
            report(sink, path, "array items are not unique");
        }
        Object itemsSpec = schema.get("items");
        if (itemsSpec instanceof Map<?, ?> itemsSchema) {
            for (int i = 0; i < list.size(); i++) {
                check(list.get(i), castSchema(itemsSchema), path + "/" + i, sink);
            }
        }
    }

    private static void validateObject(final Map<?, ?> map, final Map<String, Object> schema,
            final String path, final List<String> sink) {
        Object requiredSpec = schema.get("required");
        if (requiredSpec instanceof List<?> requiredFields) {
            for (Object field : requiredFields) {
                if (!map.containsKey(String.valueOf(field))) {
                    report(sink, path, "missing required property: " + field);
                }
            }
        }
        Object propertiesSpec = schema.get("properties");
        if (propertiesSpec instanceof Map<?, ?> properties) {
            for (Map.Entry<?, ?> entry : properties.entrySet()) {
                String propName = String.valueOf(entry.getKey());
                if (map.containsKey(propName) && entry.getValue() instanceof Map<?, ?> propSchema) {
                    check(map.get(propName), castSchema(propSchema), path + "/" + propName, sink);
                }
            }
        }
    }

    /**
     * 判定数组元素是否按 JSON 值语义唯一（数值归一——1、1L、1.0 同值；
     * 供 uniqueItems 校验与 required/enum 预检两处消费）。
     *
     * <p>成对比较（O(n²)）：uniqueItems/enum 数组为模型生成的中小数组，
     * 且可经 maxItems 封顶。</p>
     *
     * @param list 待判数组
     * @return 唯一为 true
     */
    public static boolean isUnique(final List<?> list) {
        for (int i = 0; i < list.size(); i++) {
            for (int j = i + 1; j < list.size(); j++) {
                if (jsonValueEquals(list.get(i), list.get(j))) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * JSON 语义相等——数值经 {@link #numericEquals} 归一（1、1L、1.0
     * 同值），容器递归同规则，其余按 {@link Objects#equals}。
     *
     * @param a 左值
     * @param b 右值
     * @return JSON 语义相等为 true
     */
    private static boolean jsonValueEquals(final Object a, final Object b) {
        if (a instanceof Number na && b instanceof Number nb) {
            return numericEquals(na, nb);
        }
        if (a instanceof List<?> la && b instanceof List<?> lb) {
            if (la.size() != lb.size()) {
                return false;
            }
            for (int i = 0; i < la.size(); i++) {
                if (!jsonValueEquals(la.get(i), lb.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (a instanceof Map<?, ?> ma && b instanceof Map<?, ?> mb) {
            if (ma.size() != mb.size() || !ma.keySet().equals(mb.keySet())) {
                return false;
            }
            for (Map.Entry<?, ?> entry : ma.entrySet()) {
                if (!jsonValueEquals(entry.getValue(), mb.get(entry.getKey()))) {
                    return false;
                }
            }
            return true;
        }
        return Objects.equals(a, b);
    }

    /**
     * 数值相等——所有数值按 IEEE double 值等同（+0.0 归一后按位比较：
     * -0.0 与 0.0 同值、NaN 仅与 NaN 相等——对齐原版校验器的 JS 数值
     * 相等语义）。
     *
     * @param a 左值
     * @param b 右值
     * @return 数值相等为 true
     */
    private static boolean numericEquals(final Number a, final Number b) {
        // IEEE 归一：+0.0 把 -0.0 归到 +0.0（NaN/无穷位型不变）后按位比较
        return Double.doubleToLongBits(a.doubleValue() + 0.0)
                == Double.doubleToLongBits(b.doubleValue() + 0.0);
    }

    /**
     * 数值序——按 IEEE double 序（仅用于大小判断，不作相等判定；+0.0
     * 归一使 -0.0 与 0.0 序等同——对齐 JS 关系运算）。
     *
     * @param a 左值
     * @param b 右值
     * @return 负/零/正
     */
    private static int compare(final Number a, final Number b) {
        return Double.compare(a.doubleValue() + 0.0, b.doubleValue() + 0.0);
    }

    /**
     * 长度/条数与界比较（整数域——BigInteger 界经 compareTo 精确比较，不经 longValue 低位截断）。
     *
     * @param count 实际长度/条数
     * @param bound 界值（已预检为非负整数）
     * @return 负/零/正
     */
    private static int compareCount(final int count, final Number bound) {
        if (bound instanceof BigInteger big) {
            return BigInteger.valueOf(count).compareTo(big);
        }
        return Long.compare(count, bound.longValue());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castSchema(final Map<?, ?> raw) {
        return (Map<String, Object>) raw;
    }

    private static String typeName(final Object instance) {
        return TYPE_NAMES.stream().filter(name -> isTypeMatch(instance, name)).findFirst()
                .orElseGet(() -> instance.getClass().getSimpleName());
    }

    private static String truncate(final Object value) {
        String text = String.valueOf(value);
        return text.length() > 50 ? text.substring(0, 50) + "..." : text;
    }
}

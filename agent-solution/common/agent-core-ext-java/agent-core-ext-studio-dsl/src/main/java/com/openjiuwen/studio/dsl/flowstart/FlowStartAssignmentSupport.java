/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowstart;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.studio.dsl.util.PathResolver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Helpers for Studio Start preDefinedFields / assignment parsing (Python start.py).
 *
 * @since 2026-08-25
 */
public final class FlowStartAssignmentSupport {
    /**
     * USER_FIELDS.
     *
     * @since 0.1.0
     */
    public static final String USER_FIELDS = "userFields";

    /**
     * SYSTEM_FIELDS.
     *
     * @since 0.1.0
     */
    public static final String SYSTEM_FIELDS = "systemFields";

    /**
     * PRE_DEFINED_FIELDS.
     *
     * @since 0.1.0
     */
    public static final String PRE_DEFINED_FIELDS = "preDefinedFields";

    /**
     * MEMORY.
     *
     * @since 0.1.0
     */
    public static final String MEMORY = "memory";

    /**
     * ASSIGNMENT.
     *
     * @since 0.1.0
     */
    public static final String ASSIGNMENT = "assignment";

    /**
     * ASSIGNMENT_SESSION.
     *
     * @since 0.1.0
     */
    public static final String ASSIGNMENT_SESSION = "session";

    /**
     * ASSIGNMENT_PERMANENT.
     *
     * @since 0.1.0
     */
    public static final String ASSIGNMENT_PERMANENT = "permanent";

    /**
     * REDIS_GLOBAL_VALS_NAME.
     *
     * @since 0.1.0
     */
    public static final String REDIS_GLOBAL_VALS_NAME = "global.vals";

    /**
     * DEFAULT_CONVERSATION_VARIABLE_TTL_SECONDS.
     *
     * @since 0.1.0
     */
    public static final long DEFAULT_CONVERSATION_VARIABLE_TTL_SECONDS = 3L * 24 * 3600;

    /** object 类型默认值的 JSON 解析器（Python start.py {@code _to_object} 等价）。 */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private FlowStartAssignmentSupport() {}

    /**
     * conversationTtlSeconds.
     *
     * @return result
     * @since 0.1.0
     */
    public static long conversationTtlSeconds() {
        String env = System.getenv("CONVERSATION_VARIABLE_STORE_TIME");
        if (env == null || env.isBlank()) {
            env = System.getProperty("studio.dsl.conversation.ttl.seconds");
        }
        if (env == null || env.isBlank()) {
            return DEFAULT_CONVERSATION_VARIABLE_TTL_SECONDS;
        }
        try {
            return Long.parseLong(env.trim());
        } catch (NumberFormatException e) {
            return DEFAULT_CONVERSATION_VARIABLE_TTL_SECONDS;
        }
    }

    /**
     * redisKey.
     *
     * @param workflowId workflowId
     * @param conversationId conversationId
     * @return result
     * @since 0.1.0
     */
    public static String redisKey(String workflowId, String conversationId) {
        return REDIS_GLOBAL_VALS_NAME + "." + workflowId + "." + conversationId;
    }

    /**
     * assignmentInputs.
     *
     * @param configs configs
     * @return result
     * @since 0.1.0
     */

    @SuppressWarnings("unchecked")
    public static Object assignmentInputs(Map<String, Object> configs) {
        if (configs == null || !configs.containsKey(PRE_DEFINED_FIELDS)) {
        return List.of();
    }
        Object pre = configs.get(PRE_DEFINED_FIELDS);
        if (!(pre instanceof Map<?, ?> preMap)) {
            return List.of();
        }
        Object inputs = preMap.get("inputs");
        return inputs == null ? List.of() : inputs;
    }

    /**
     * extractSessionVarDefs.
     *
     * @param data data
     * @return result
     * @since 0.1.0
     */
    public static Map<String, Object> extractSessionVarDefs(Object data) {
        return extractAssignmentValues(data, ASSIGNMENT_SESSION);
    }

    /**
     * extractAssignmentValues.
     *
     * @param data data
     * @param timeType timeType
     * @return result
     * @since 0.1.0
     */
    public static Map<String, Object> extractAssignmentValues(Object data, String timeType) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (data instanceof List<?> list) {
            for (Object item : list) {
                result.putAll(extractAssignmentValues(item, timeType));
            }
        } else if (data instanceof Map<?, ?> raw) {
            Map<String, Object> map = stringKeyed(raw);
            String aging = String.valueOf(map.getOrDefault("aging_level", ""));
            if (ASSIGNMENT_PERMANENT.equals(aging)) {
                aging = ASSIGNMENT_SESSION;
            }
            if (ASSIGNMENT.equals(String.valueOf(map.get("storage_method"))) && timeType.equals(aging)) {
                collectAssignmentEntry(map, timeType, result);
            }
            if (map.containsKey("schema") && !ASSIGNMENT.equals(String.valueOf(map.get("storage_method")))) {
                result.putAll(extractAssignmentValues(map.get("schema"), timeType));
            }
        } else {
            String.valueOf(Boolean.FALSE);
        }
        return result;
    }

    private static void collectAssignmentEntry(Map<String, Object> map, String timeType, Map<String, Object> result) {
        String varId = String.valueOf(map.getOrDefault("id", ""));
        if (varId.isBlank()) {
            return;
        }
        String type = String.valueOf(map.getOrDefault("type", "")).toLowerCase(Locale.ROOT);
        if ("object".equals(type) && map.containsKey("default_value")) {
            // Python start.py: object 变量整体 default_value 优先（JSON 字符串 → dict），
            // 空默认（None/''/'{}'）时才从子字段默认值组装；不做子字段平铺
            // （_extract_assignment_values object 分支 + _assemble_object_default）。
            // 无 default_value 的 object 包装项（id=memory）仍走下面的子 schema 平铺，
            // 与真实 IR / Python 递归分支一致。
            Object converted = transformType("object", map.get("default_value"));
            Map<String, Object> objectValue = converted instanceof Map<?, ?> m ? stringKeyed(m) : null;
            if (objectValue == null || objectValue.isEmpty()) {
                Map<String, Object> assembled = assembleObjectDefault(map.get("schema"));
                objectValue = assembled.isEmpty() ? null : assembled;
            }
            // key 保留：Redis 会话变量读写与 SetVariable 持久化都以 values_define 成员为门控
            result.put(varId, objectValue);
            return;
        }
        if (map.containsKey("schema")) {
            result.putAll(extractAssignmentValues(map.get("schema"), timeType));
            return;
        }
        if (map.containsKey("default_value")) {
            // array / 标量：取本层 default_value（array 不递归元素 schema）
            result.put(varId, transformType(type, map.get("default_value")));
        }
    }

    /**
     * 从子字段默认值组装 object 变量的默认值，镜像 Python
     * {@code start.py:_assemble_object_default}：嵌套 object 自身默认优先、为空才递归组装；
     * 标量/array 子字段的空默认跳过；组装结果为空则该子字段整体跳过。
     *
     * @param subfields object 变量的 schema（子字段定义）
     * @return 组装出的默认值 map（可能为空）
     * @since 2026-10-27
     */
    private static Map<String, Object> assembleObjectDefault(Object subfields) {
        Map<String, Object> assembled = new LinkedHashMap<>();
        if (!(subfields instanceof List<?> list)) {
            return assembled;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> raw) {
                assembleSubField(stringKeyed(raw), assembled);
            }
        }
        return assembled;
    }

    /**
     * Assemble one object sub-field default into {@code assembled} — Python
     * {@code start.py:_assemble_object_default} per-field branch.
     *
     * @param sub sub-field definition (string-keyed)
     * @param assembled accumulated defaults (mutable)
     */
    private static void assembleSubField(Map<String, Object> sub, Map<String, Object> assembled) {
        String subId = String.valueOf(sub.getOrDefault("id", ""));
        if (subId.isBlank()) {
            return;
        }
        String subType = String.valueOf(sub.getOrDefault("type", "string")).toLowerCase(Locale.ROOT);
        Object subDefault = sub.get("default_value");
        if ("object".equals(subType)) {
            Optional<Object> nested = assembleNestedObject(sub, subDefault);
            if (nested.isPresent()) {
                assembled.put(subId, nested.get());
            }
            return;
        }
        // 标量/array：空默认跳过（0 / false 是合法默认值，需显式比较）
        if (subDefault != null && !"".equals(subDefault)) {
            Object converted = transformType(subType, subDefault);
            if (converted != null && !"".equals(converted)
                    && !(converted instanceof List<?> emptyList && emptyList.isEmpty())
                    && !(converted instanceof Map<?, ?> emptyMap && emptyMap.isEmpty())) {
                assembled.put(subId, converted);
            }
        }
    }

    /**
     * Nested object default for one sub-field: its own non-empty default wins, otherwise the
     * child schema is assembled recursively.
     *
     * @param sub sub-field definition
     * @param subDefault sub-field {@code default_value}
     * @return nested default map, or empty when none assembles
     */
    private static Optional<Object> assembleNestedObject(Map<String, Object> sub, Object subDefault) {
        Object nested = transformType("object", subDefault);
        if (nested instanceof Map<?, ?> nestedMap && !nestedMap.isEmpty()) {
            return Optional.of(nested);
        }
        Map<String, Object> assembledNested = assembleObjectDefault(sub.get("schema"));
        if (!assembledNested.isEmpty()) {
            return Optional.of(assembledNested);
        }
        return Optional.empty();
    }

    /**
     * predefinedMemoryKeys.
     *
     * @param assignmentInputs assignmentInputs
     * @return result
     * @since 0.1.0
     */
    public static Set<String> predefinedMemoryKeys(Object assignmentInputs) {
        Set<String> keys = new LinkedHashSet<>();
        if (!(assignmentInputs instanceof List<?> list)) {
            return keys;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> raw) {
                Map<String, Object> map = stringKeyed(raw);
                if (MEMORY.equals(String.valueOf(map.get("id")))) {
                    collectMemorySchemaKeys(map.get("schema"), keys);
                }
            }
        }
        return keys;
    }

    private static void collectMemorySchemaKeys(Object schema, Set<String> keys) {
        if (!(schema instanceof List<?> fields)) {
            return;
        }
        for (Object field : fields) {
            if (field instanceof Map<?, ?> f) {
                Object id = f.get("id");
                if (id != null) {
                    keys.add(String.valueOf(id));
                }
            }
        }
    }

    /**
     * transformType.
     *
     * @param dataType dataType
     * @param dataValue dataValue
     * @return result
     * @since 0.1.0
     */
    public static Object transformType(String dataType, Object dataValue) {
        return transformTypeOptional(dataType, dataValue).orElse(null);
    }

    private static Optional<Object> transformTypeOptional(String dataType, Object dataValue) {
        if (!"string".equals(dataType) && (dataValue == null || "".equals(dataValue))) {
            return Optional.empty();
        }
        try {
            return switch (dataType) {
                case "integer" -> transformInteger(dataValue);
                case "boolean" -> transformBoolean(dataValue);
                case "number" -> transformNumber(dataValue);
                case "string" -> Optional.of(String.valueOf(dataValue));
                case "object" -> transformObject(dataValue);
                case "array" -> transformArray(dataValue);
                default -> Optional.ofNullable(dataValue);
            };
        } catch (NullPointerException | ClassCastException
            | IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException e) {
            return Optional.ofNullable(dataValue);
        }
    }

    private static Optional<Object> transformInteger(Object dataValue) {
        if (dataValue instanceof Boolean b) {
            return Optional.of(b ? 1 : 0);
        }
        return Optional.of(
                dataValue instanceof Number n
                        ? n.intValue()
                        : Integer.parseInt(String.valueOf(dataValue)));
    }

    private static Optional<Object> transformBoolean(Object dataValue) {
        // Python bool(x): non-empty string → True (incl. "false")
        if (dataValue instanceof Boolean b) {
            return Optional.of(b);
        }
        if (dataValue instanceof String s) {
            return Optional.of(!s.isEmpty());
        }
        if (dataValue instanceof Number n) {
            return Optional.of(n.doubleValue() != 0.0);
        }
        return Optional.of(true);
    }

    private static Optional<Object> transformNumber(Object dataValue) {
        // Python DATA_TYPE_CONVERSION["number"] is a non-callable tuple → falls back to original;
        // intended enum semantics: coerce via float
        if (dataValue instanceof Number n) {
            return Optional.of(n.doubleValue());
        }
        return Optional.of(Double.parseDouble(String.valueOf(dataValue)));
    }

    private static Optional<Object> transformObject(Object dataValue) {
        if (dataValue instanceof Map<?, ?>) {
            return Optional.of(dataValue);
        }
        if (dataValue instanceof String text) {
            // Python start.py _to_object: JSON 字符串按 json.loads 解析为 dict；
            // 非 JSON 字符串在 _transform_type 中吞掉异常并返回原值
            try {
                JsonNode node = MAPPER.readTree(text);
                if (node != null && node.isObject()) {
                    return Optional.of(MAPPER.convertValue(node, Map.class));
                }
            } catch (JsonProcessingException | IllegalArgumentException e) {
                return Optional.of(dataValue);
            }
        }
        // Python dict(x) fails → return original
        return Optional.ofNullable(dataValue);
    }

    private static Optional<Object> transformArray(Object dataValue) {
        if (dataValue instanceof List<?>) {
            return Optional.of(dataValue);
        }
        // Python list(x) may succeed for iterable strings; keep original on non-List for Studio IR
        return Optional.ofNullable(dataValue);
    }

    /**
     * validateRequired.
     *
     * @param configs configs
     * @param inputs inputs
     * @since 0.1.0
     */
    public static void validateRequired(Map<String, Object> configs, Map<String, Object> inputs) {
        List<String> missing = new ArrayList<>();
        for (Map<String, Object> variable : userFieldInputs(configs)) {
            if (Boolean.TRUE.equals(variable.get("required"))
                    || "true".equals(String.valueOf(variable.get("required")))) {
                String id = String.valueOf(variable.getOrDefault("id", ""));
                if (!id.isBlank() && !inputs.containsKey(id)) {
                    missing.add(id);
                }
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("Missing required variables: " + missing);
        }
    }

    /**
     * fillDefaults.
     *
     * @param configs configs
     * @param inputs inputs
     * @return result
     * @since 0.1.0
     */
    public static Map<String, Object> fillDefaults(Map<String, Object> configs, Map<String, Object> inputs) {
        Map<String, Object> defaults = new LinkedHashMap<>();
        for (Map<String, Object> variable : userFieldInputs(configs)) {
            if (!variable.containsKey("id")) {
                continue;
            }
            Object def = variable.get("default_value");
            if (def != null && !"".equals(def)) {
                defaults.put(String.valueOf(variable.get("id")), def);
            }
        }
        if (inputs == null || inputs.isEmpty()) {
            return defaults;
        }
        // Python start._fill_default_values: 对有默认值的字段，None 不覆盖默认值
        // （控制器调子工作流时 schema 解析会给未赋值字段填 None）。无默认值的字段照原样保留。
        Map<String, Object> merged = new LinkedHashMap<>(defaults);
        for (Map.Entry<String, Object> e : inputs.entrySet()) {
            if (e.getValue() == null && defaults.containsKey(e.getKey())) {
                continue;
            }
            merged.put(e.getKey(), e.getValue());
        }
        return merged;
    }

    /**
     * userFieldInputs.
     *
     * @param configs configs
     * @return result
     * @since 0.1.0
     */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> userFieldInputs(Map<String, Object> configs) {
        Object uf = configs == null ? null : configs.get(USER_FIELDS);
        if (!(uf instanceof Map<?, ?> ufMap)) {
            return List.of();
        }
        Object inputs = ufMap.get("inputs");
        if (!(inputs instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) {
                out.add(stringKeyed(m));
            }
        }
        return out;
    }

    /**
     * startUserFieldsFromOutputs.
     *
     * @param configs configs
     * @return result
     * @since 0.1.0
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> startUserFieldsFromOutputs(Map<String, Object> configs) {
        Map<String, Object> startUserFields = new LinkedHashMap<>();
        Object uf = configs == null ? null : configs.get(USER_FIELDS);
        if (!(uf instanceof Map<?, ?> ufMap)) {
            return startUserFields;
        }
        Object outputs = ufMap.get("outputs");
        if (!(outputs instanceof List<?> list)) {
            return startUserFields;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) {
                Map<String, Object> field = stringKeyed(m);
                startUserFields.put(String.valueOf(field.getOrDefault("id",
                        "")), field.getOrDefault("default_value", ""));
            }
        }
        return startUserFields;
    }

    /**
     * userInputMemoryVar.
     *
     * @param inputs inputs
     * @return result
     * @since 0.1.0
     */
    public static Map<String, Object> userInputMemoryVar(Map<String, Object> inputs) {
        Set<String> notVars = Set.of("query", "sys", "conversationId", "userId", "conversationHistory");
        Object gv = inputs.get("global_variables");
        if (!(gv instanceof Map<?, ?>)) {
            // Host envelope: Start inputs may still wrap the host globals under userFields.
            // Python sub-workflow flattens them to top level; tolerate either shape.
            Object uf = inputs.get(USER_FIELDS);
            if (uf instanceof Map<?, ?> um) {
                gv = um.get("global_variables");
            }
        }
        if (!(gv instanceof Map<?, ?> raw)) {
            return Map.of();
        }
        Map<String, Object> memory = new LinkedHashMap<>();
        stringKeyed(raw).forEach((k, v) -> {
            if (!notVars.contains(k)) {
                memory.put(k, v);
            }
        });
        return memory;
    }

    /**
     * Resolve session-var {@code default_value} templates against Start userFields before seeding
     * {@code memory} / {@code MEMORY_VARIABLE}. Unresolved {@code ${…}} become {@code null} (never
     * persist the template literal into Redis — onsite FEAT-031 pollution).
     *
     * @param sessionVarDefs raw defs from {@link #extractSessionVarDefs(Object)}
     * @param userFields Start inputs after fillDefaults (host metadata.inputs)
     * @return copy with ref defaults resolved
     */
    public static Map<String, Object> resolveDefaultValueRefs(
            Map<String, Object> sessionVarDefs, Map<String, Object> userFields) {
        if (sessionVarDefs == null || sessionVarDefs.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> uf = userFields == null ? Map.of() : userFields;
        Map<String, Object> lookupRoot = buildDefaultValueLookupRoot(uf);
        Map<String, Object> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : sessionVarDefs.entrySet()) {
            resolved.put(e.getKey(), resolveOneDefaultValue(e.getValue(), lookupRoot, uf).orElse(null));
        }
        return resolved;
    }

    /**
     * Whether {@code value} is a whole-string {@code ${…}} ref template (not a mixed literal).
     *
     * @param value candidate
     * @return true when the trimmed string is a single ref
     */
    public static boolean isRefTemplate(Object value) {
        if (!(value instanceof String s)) {
            return false;
        }
        String t = s.trim();
        return t.startsWith("${") && t.endsWith("}") && t.length() > 3;
    }

    private static Optional<Object> resolveOneDefaultValue(
            Object value, Map<String, Object> lookupRoot, Map<String, Object> userFields) {
        if (!isRefTemplate(value)) {
            return Optional.ofNullable(value);
        }
        String path = stripRefBraces(String.valueOf(value).trim());
        Optional<Object> fromPath = PathResolver.get(lookupRoot, path);
        if (fromPath.isPresent()) {
            return nonTemplateValue(fromPath.get());
        }
        // Leaf fallback only for Start namespaces — never steal other_node.*.leaf.
        if (!allowsSimpleNameFallback(path)) {
            return Optional.empty();
        }
        String simple = path.contains(".") ? path.substring(path.lastIndexOf('.') + 1) : path;
        if (!userFields.containsKey(simple)) {
            return Optional.empty();
        }
        return nonTemplateValue(userFields.get(simple));
    }

    /**
     * Whether a missed dotted path may fall back to Start userFields by leaf name.
     *
     * <p>Allowed: bare leaf, {@code userFields.*}, {@code node_start|node-start.*}.
     *
     * @param path ref path without {@code ${}}
     * @return true when leaf fallback is safe
     */
    static boolean allowsSimpleNameFallback(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        if (!path.contains(".")) {
            return true;
        }
        String head = path.substring(0, path.indexOf('.'));
        return USER_FIELDS.equals(head)
                || "node_start".equals(head)
                || "node-start".equals(head);
    }

    private static Optional<Object> nonTemplateValue(Object hit) {
        if (isRefTemplate(hit)) {
            return Optional.empty();
        }
        return Optional.ofNullable(hit);
    }

    /**
     * Lookup root for Studio Start refs: flat userFields plus {@code node_start}/{@code node-start}
     * wrappers so both underscore and hyphen IR ids resolve.
     *
     * @param userFields filled Start inputs
     * @return nested lookup map
     */
    static Map<String, Object> buildDefaultValueLookupRoot(Map<String, Object> userFields) {
        Map<String, Object> root = new LinkedHashMap<>(userFields);
        root.put(USER_FIELDS, userFields);
        Map<String, Object> startBag = new LinkedHashMap<>();
        startBag.put(USER_FIELDS, userFields);
        root.put("node_start", startBag);
        root.put("node-start", startBag);
        return root;
    }

    static String stripRefBraces(String ref) {
        String s = ref.trim();
        if (s.startsWith("${") && s.endsWith("}")) {
            return s.substring(2, s.length() - 1);
        }
        return s;
    }

    /**
     * stringKeyed.
     *
     * @param raw raw
     * @return result
     * @since 0.1.0
     */
    public static Map<String, Object> stringKeyed(Map<?, ?> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        raw.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }
}

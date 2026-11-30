/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowstart;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Structural projection of Start {@code userFields} through their declared IR schema.
 *
 * <p>Python Studio runner ({@code force_convert} in
 * {@code jiuwen/orchestration/flow/utils.py}, applied by {@code type_convert_inputs} /
 * {@code type_convert_outputs}) rebuilds object values from the declared {@code schema},
 * so keys that the IR does not declare are dropped at the node boundary. The controller's
 * {@code messages} history is the visible case: the controller history carries the internal
 * {@code agent_id} filter tag, while the Start node declares each message as
 * {@code {role, content}} — Python therefore renders the intent prompt without
 * {@code agent_id}.</p>
 *
 * <p>This class mirrors only the structural part of the conversion (object key projection and
 * array element projection). Scalar coercion stays with
 * {@link FlowStartAssignmentSupport#transformType}; untouched values pass through as-is.</p>
 *
 * @since 0.1.3
 */
final class UserFieldSchemaProjector {
    private UserFieldSchemaProjector() {
    }

    /**
     * Project declared fields of a userFields map; undeclared fields are preserved.
     *
     * @param values userFields value map
     * @param definitions IR {@code userFields.outputs} definitions
     * @return projected map (new instance; input unchanged)
     */
    static Map<String, Object> projectFields(Map<String, Object> values, List<?> definitions) {
        if (values == null) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> projected = new LinkedHashMap<>(values);
        if (definitions == null) {
            return projected;
        }
        for (Object item : definitions) {
            if (!(item instanceof Map<?, ?> definition)) {
                continue;
            }
            String id = stringOf(definition.get("id"));
            if (id.isEmpty() || !values.containsKey(id)) {
                continue;
            }
            projected.put(id, projectValue(values.get(id), definition));
        }
        return projected;
    }

    private static Object projectValue(Object value, Map<?, ?> definition) {
        String type = stringOf(definition.get("type")).toLowerCase(java.util.Locale.ROOT);
        Object schema = definition.get("schema");
        if ("object".equals(type) && schema instanceof List<?> fields && value instanceof Map<?, ?> map) {
            Map<String, Object> projected = new LinkedHashMap<>();
            for (Object item : fields) {
                if (!(item instanceof Map<?, ?> field)) {
                    continue;
                }
                String id = stringOf(field.get("id"));
                if (id.isEmpty() || !map.containsKey(id)) {
                    continue;
                }
                projected.put(id, projectValue(map.get(id), field));
            }
            return projected;
        }
        if ("array".equals(type) && schema instanceof Map<?, ?> element && value instanceof List<?> list) {
            List<Object> projected = new ArrayList<>(list.size());
            for (Object item : list) {
                projected.add(projectValue(item, element));
            }
            return projected;
        }
        return value;
    }

    private static String stringOf(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.openjiuwen.core.session.utils.SessionUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * When an inputs schema references {@code MEMORY_VARIABLE.*}, wrap it as a Vertex
 * {@link Function} transformer so {@code getInputsByTransformer(dump)} can resolve against
 * both {@code io_state} and {@code global_state}. Plain {@code getInputs(Map)} only walks
 * io_state and would leave rewritten Studio memory refs as null.
 *
 * @since 0.1.2
 */
public final class IrMemoryAwareInputs {
    private static final String MEMORY_MARKER = "MEMORY_VARIABLE";

    private IrMemoryAwareInputs() {
        throw new AssertionError("no IrMemoryAwareInputs instances");
    }

    /**
     * Wrap a schema map when it (recursively) mentions {@code MEMORY_VARIABLE}; otherwise return
     * the map unchanged (or null).
     *
     * @param schema converted IR inputs schema (may be null)
     * @return Map or Function suitable for {@code addWorkflowComp} / {@code setEndComp}
     */
    public static Object wrapIfNeeded(Map<String, Object> schema) {
        return wrapIfNeeded(schema, "");
    }

    /**
     * Wrap a schema that references {@code MEMORY_VARIABLE}, scoping intra-workflow node refs.
     *
     * <p>core 0.1.17 resolves a <em>plain</em> input schema with {@code parentId} scoping, so
     * {@code ${node_start.userFields.x}} inside a sub-workflow resolves against the enclosing
     * composite's io bucket. The transformer path (this method) only receives the state dump and
     * has no {@code parentId}, so those refs were resolved against the <em>root</em> io state —
     * returning null inside any sub-workflow (real bundle: 前处理 card list arrived as null →
     * 选卡 {@code cardList[0]} IndexError). Prefixing {@code node_*} refs with the runtime
     * executable-id chain makes the dump-root lookup exact.</p>
     *
     * @param schema converted IR inputs schema (may be null)
     * @param scopePrefix dotted executable-id chain of enclosing composites (empty at top level)
     * @return Map or Function suitable for {@code addWorkflowComp} / {@code setEndComp}
     */
    public static Object wrapIfNeeded(Map<String, Object> schema, String scopePrefix) {
        if (schema == null || schema.isEmpty() || !containsMemoryRef(schema)) {
            return schema;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> scoped = (Map<String, Object>) applyScopePrefix(schema, scopePrefix);
        Map<String, Object> frozen = Map.copyOf(deepCopyMap(scoped));
        return (Function<Object, Object>) dump -> resolveFromDump(dump, frozen);
    }

    /**
     * Rewrite whole-string Studio node refs ({@code ${node_xxx...}}) to {@code ${<scope>.node_xxx...}}.
     *
     * @param value schema value
     * @param scopePrefix dotted scope prefix (blank leaves the schema untouched)
     * @return scoped copy
     */
    @SuppressWarnings("unchecked")
    static Object applyScopePrefix(Object value, String scopePrefix) {
        if (scopePrefix == null || scopePrefix.isBlank()) {
            return value;
        }
        if (value instanceof String text) {
            return scopeRef(text, scopePrefix);
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                out.put(String.valueOf(e.getKey()), applyScopePrefix(e.getValue(), scopePrefix));
            }
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new java.util.ArrayList<>(list.size());
            for (Object item : list) {
                out.add(applyScopePrefix(item, scopePrefix));
            }
            return out;
        }
        return value;
    }

    private static String scopeRef(String text, String scopePrefix) {
        String trimmed = text.trim();
        if (!trimmed.startsWith("${") || !trimmed.endsWith("}")) {
            return text;
        }
        String path = trimmed.substring(2, trimmed.length() - 1).trim();
        if (!path.startsWith("node_") || path.startsWith(scopePrefix + ".")) {
            return text;
        }
        return "${" + scopePrefix + "." + path + "}";
    }

    /**
     * Resolve schema against a WorkflowStateCollection {@code dump()} payload.
     *
     * @param dumpObj dump map
     * @param schema inputs schema
     * @return resolved inputs (typically a Map)
     */
    @SuppressWarnings("unchecked")
    static Object resolveFromDump(Object dumpObj, Map<String, Object> schema) {
        if (schema == null) {
            return Map.of();
        }
        Map<String, Object> root = new LinkedHashMap<>();
        if (dumpObj instanceof Map<?, ?> dump) {
            Object io = dump.get("io_state");
            if (io instanceof Map<?, ?> m) {
                root.putAll((Map<String, Object>) m);
            }
            mergeNestedGlobals(root, dump.get("global_state"));
            mergePendingGlobalUpdates(root, dump.get("global_state_updates"));
        }
        return SessionUtils.getBySchema(schema, root);
    }

    @SuppressWarnings("unchecked")
    private static void mergeNestedGlobals(Map<String, Object> root, Object global) {
        if (!(global instanceof Map<?, ?> m) || m.isEmpty()) {
            return;
        }
        // Global keys are already nested (updateDict on MEMORY_VARIABLE.x → MEMORY_VARIABLE map).
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String k = String.valueOf(e.getKey());
            Object v = e.getValue();
            if (v instanceof Map<?, ?> nested && root.get(k) instanceof Map<?, ?> existing) {
                Map<String, Object> merged = new LinkedHashMap<>((Map<String, Object>) existing);
                merged.putAll((Map<String, Object>) nested);
                root.put(k, merged);
            } else {
                root.put(k, v);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void mergePendingGlobalUpdates(Map<String, Object> root, Object updates) {
        if (!(updates instanceof Map<?, ?> byNode) || byNode.isEmpty()) {
            return;
        }
        for (Object lists : byNode.values()) {
            if (!(lists instanceof List<?> list)) {
                continue;
            }
            for (Object patch : list) {
                if (patch instanceof Map<?, ?> m) {
                    SessionUtils.updateDict(new LinkedHashMap<>((Map<String, Object>) m), root, true);
                }
            }
        }
    }

    private static boolean containsMemoryRef(Object value) {
        if (value instanceof String s) {
            return s.contains(MEMORY_MARKER);
        }
        if (value instanceof Map<?, ?> m) {
            for (Object v : m.values()) {
                if (containsMemoryRef(v)) {
                    return true;
                }
            }
            return false;
        }
        if (value instanceof List<?> list) {
            for (Object v : list) {
                if (containsMemoryRef(v)) {
                    return true;
                }
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopyMap(Map<String, Object> src) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : src.entrySet()) {
            Object v = e.getValue();
            if (v instanceof Map<?, ?> m) {
                out.put(e.getKey(), deepCopyMap((Map<String, Object>) m));
            } else if (v instanceof List<?> list) {
                out.put(e.getKey(), List.copyOf(list));
            } else {
                out.put(e.getKey(), v);
            }
        }
        return out;
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pulls {@code ${node_*.userFields.*}} / {@code ${node_*.systemFields.*}} refs out of branch
 * {@code boolExpression} strings and merges them into the branch node's inputs schema so Core can
 * resolve upstream values before {@code FlowBranchNode} evaluates conditions.
 *
 * <p>Refs are stored under their full Studio path (nested maps) so two upstream nodes with the same
 * field id (e.g. {@code node_a.userFields.status} vs {@code node_b.userFields.status}) do not
 * collapse into one flat key. A flat short-name alias is added only when that field id is unique.
 *
 * @since 0.1.2
 */
final class BranchConditionInputs {
    private static final Pattern REF = Pattern.compile("\\$\\{([^}]+)}");

    private BranchConditionInputs() {}

    /**
     * Augment a branch component inputs schema with refs found in {@code configs.branches}.
     *
     * @param inputsSchema converted IR inputs (may be null)
     * @param node IR branch component map
     * @return schema with injected userFields/systemFields templates, or original when nothing to add
     */
    static Map<String, Object> augment(Map<String, Object> inputsSchema, Map<String, Object> node) {
        Map<String, String> pathTemplates = new LinkedHashMap<>();
        Set<String> aliasEligible = new LinkedHashSet<>();
        collectRefs(node, pathTemplates, aliasEligible);
        if (pathTemplates.isEmpty()) {
            return inputsSchema;
        }
        Map<String, Object> schema =
                inputsSchema == null ? new LinkedHashMap<>() : new LinkedHashMap<>(inputsSchema);
        Map<String, Object> userBag = copyBag(schema.get("userFields"));
        for (Map.Entry<String, String> e : pathTemplates.entrySet()) {
            putNestedTemplate(userBag, e.getKey(), e.getValue());
        }
        addUniqueFlatAliases(userBag, pathTemplates, aliasEligible);
        schema.put("userFields", userBag);
        return schema;
    }

    /**
     * Scan branch configs for expression refs keyed by full Studio path (no short-name collapse).
     *
     * @param node IR node
     * @param pathTemplates full path → {@code ${…}} template
     * @param aliasEligible paths whose ref is a simple leaf (flat alias allowed)
     */
    private static void collectRefs(
            Map<String, Object> node,
            Map<String, String> pathTemplates,
            Set<String> aliasEligible) {
        if (node == null) {
            return;
        }
        Object configsObj = node.get("configs");
        if (!(configsObj instanceof Map<?, ?> configs)) {
            return;
        }
        Object branches = configs.get("branches");
        if (!(branches instanceof List<?> list)) {
            return;
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) {
                continue;
            }
            scanExpression(m.get("boolExpression"), pathTemplates, aliasEligible);
            scanExpression(m.get("condition"), pathTemplates, aliasEligible);
            scanExpression(m.get("expression"), pathTemplates, aliasEligible);
            Object conditions = m.get("conditions");
            if (conditions instanceof List<?> condList) {
                for (Object c : condList) {
                    scanExpression(c, pathTemplates, aliasEligible);
                }
            } else {
                scanExpression(conditions, pathTemplates, aliasEligible);
            }
        }
    }

    /**
     * Extract Studio path refs from one expression value.
     *
     * @param expression raw condition
     * @param pathTemplates injectable path → template
     * @param aliasEligible simple-leaf paths that may also get a flat short-name alias
     */
    private static void scanExpression(
            Object expression,
            Map<String, String> pathTemplates,
            Set<String> aliasEligible) {
        if (expression == null) {
            return;
        }
        if (expression instanceof Map<?, ?> m) {
            m.values().forEach(v -> scanExpression(v, pathTemplates, aliasEligible));
            return;
        }
        if (expression instanceof List<?> list) {
            list.forEach(v -> scanExpression(v, pathTemplates, aliasEligible));
            return;
        }
        String text = String.valueOf(expression);
        Matcher matcher = REF.matcher(text);
        while (matcher.find()) {
            String inner = matcher.group(1).trim();
            Optional<String> injectPath = injectableStudioPath(inner);
            if (injectPath.isEmpty()) {
                continue;
            }
            String path = injectPath.get();
            pathTemplates.putIfAbsent(path, "${" + path + "}");
            if (path.equals(inner)) {
                aliasEligible.add(path);
            }
        }
    }

    /**
     * Shallowest index-free path that carries the referenced value, or {@code null} when the ref
     * is not a Studio node field path.
     *
     * <p>Studio conditions may dereference nested objects / array items, e.g.
     * {@code node_x.userFields.data.preHandlerResult} or
     * {@code node_x.userFields.group1[0].processResult}. Injecting the whole dotted leaf into
     * the inputs schema would require template keys the core resolver cannot address
     * ({@code group1[0]}); injecting the container ({@code data} / {@code group1}) lets
     * {@link com.openjiuwen.studio.dsl.util.ConditionEvaluator} resolve the remaining segments
     * at evaluation time.</p>
     *
     * @param inner {@code ${…}} inner path
     * @return injectable path, or empty when the ref is not a Studio node field path
     */
    private static Optional<String> injectableStudioPath(String inner) {
        if (inner == null || inner.isBlank()) {
            return Optional.empty();
        }
        String text = inner.trim();
        String marker;
        if (text.startsWith("start.userFields.")) {
            marker = "start.userFields.";
        } else if (text.startsWith("start.systemFields.")) {
            marker = "start.systemFields.";
        } else if (text.startsWith("node_") || text.startsWith("node.") || text.startsWith("start.")) {
            int uf = text.indexOf(".userFields.");
            int sf = text.indexOf(".systemFields.");
            if (uf >= 0) {
                marker = text.substring(0, uf + ".userFields.".length());
            } else if (sf >= 0) {
                marker = text.substring(0, sf + ".systemFields.".length());
            } else {
                return Optional.empty();
            }
        } else {
            return Optional.empty();
        }
        if (text.length() <= marker.length()) {
            return Optional.empty();
        }
        String field = text.substring(marker.length());
        int cut = field.length();
        int dot = field.indexOf('.');
        int bracket = field.indexOf('[');
        if (dot >= 0) {
            cut = Math.min(cut, dot);
        }
        if (bracket >= 0) {
            cut = Math.min(cut, bracket);
        }
        if (cut <= 0) {
            return Optional.empty();
        }
        return Optional.of(marker + field.substring(0, cut));
    }

    /**
     * Write {@code template} at the nested dotted path under {@code bag} (putIfAbsent on leaf).
     *
     * @param bag mutable bag (branch userFields)
     * @param dottedPath Studio path e.g. {@code node_a.userFields.status}
     * @param template {@code ${…}} value
     */
    @SuppressWarnings("unchecked")
    static void putNestedTemplate(Map<String, Object> bag, String dottedPath, String template) {
        if (bag == null || dottedPath == null || dottedPath.isBlank() || template == null) {
            return;
        }
        String[] parts = dottedPath.split("\\.");
        Map<String, Object> cur = bag;
        for (int i = 0; i < parts.length - 1; i++) {
            Object existing = cur.get(parts[i]);
            Map<String, Object> child;
            if (existing instanceof Map<?, ?> m) {
                child = new LinkedHashMap<>();
                m.forEach((k, v) -> child.put(String.valueOf(k), v));
            } else {
                child = new LinkedHashMap<>();
            }
            cur.put(parts[i], child);
            cur = child;
        }
        cur.putIfAbsent(parts[parts.length - 1], template);
    }

    /**
     * Flat short-name alias only when that leaf field appears once (keeps loginFlag-style inject).
     *
     * @param userBag branch userFields bag
     * @param pathTemplates full path → template
     * @param aliasEligible paths whose ref may also get a flat short-name alias
     */
    private static void addUniqueFlatAliases(
            Map<String, Object> userBag,
            Map<String, String> pathTemplates,
            Set<String> aliasEligible) {
        Map<String, String> leafToTemplate = new LinkedHashMap<>();
        Set<String> ambiguous = new LinkedHashSet<>();
        for (Map.Entry<String, String> e : pathTemplates.entrySet()) {
            if (!aliasEligible.contains(e.getKey())) {
                continue;
            }
            String leaf = e.getKey().substring(e.getKey().lastIndexOf('.') + 1);
            if (ambiguous.contains(leaf)) {
                continue;
            }
            if (leafToTemplate.containsKey(leaf)) {
                leafToTemplate.remove(leaf);
                ambiguous.add(leaf);
            } else {
                leafToTemplate.put(leaf, e.getValue());
            }
        }
        for (Map.Entry<String, String> e : leafToTemplate.entrySet()) {
            userBag.putIfAbsent(e.getKey(), e.getValue());
        }
    }

    private static Map<String, Object> copyBag(Object existing) {
        if (!(existing instanceof Map<?, ?> m)) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> bag = new LinkedHashMap<>();
        m.forEach((k, v) -> bag.put(String.valueOf(k), v));
        return bag;
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Locks {@link IrMemoryAwareInputs} scope handling: core 0.1.17 resolves plain schemas with the
 * node's {@code parentId} scoping, but the transformer path only sees the state dump. Refs inside
 * a sub-workflow ({@code ${node_start.userFields.x}} / {@code ${node_x.userFields.y}}) must carry
 * the enclosing composite's executable-id prefix to resolve from the dump root.
 *
 * @since 0.1.3
 */
class IrMemoryAwareInputsScopeTest {
    private static final String SCOPE = "composite_node_1_node_domain_objects_payer";

    @SuppressWarnings("unchecked")
    private static Map<String, Object> resolve(Object wrapped, Map<String, Object> dump) {
        return (Map<String, Object>) ((Function<Object, Object>) wrapped).apply(dump);
    }

    private static Map<String, Object> card() {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("cardNum", "6225122940904303517");
        return card;
    }

    private static Map<String, Object> dump() {
        List<Object> cards = List.of(card());
        Map<String, Object> mainStart = new LinkedHashMap<>();
        mainStart.put("userFields", new LinkedHashMap<>(Map.of("query", "转账")));
        Map<String, Object> childStart = new LinkedHashMap<>();
        childStart.put("userFields", new LinkedHashMap<>(Map.of("ori_cardList", cards)));
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("node_start", childStart);
        Map<String, Object> io = new LinkedHashMap<>();
        io.put("node_start", mainStart);
        io.put(SCOPE, scope);
        Map<String, Object> dump = new LinkedHashMap<>();
        dump.put("io_state", io);
        dump.put("global_state", Map.of("MEMORY_VARIABLE", Map.of("payCarList", cards)));
        return dump;
    }

    private static Map<String, Object> mixedSchema() {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("ori_cardList", "${node_start.userFields.ori_cardList}");
        fields.put("payCarList", "${MEMORY_VARIABLE.payCarList}");
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("userFields", fields);
        return schema;
    }

    @Test
    void scopedChildRefsResolveFromDumpRoot() {
        Object wrapped = IrMemoryAwareInputs.wrapIfNeeded(mixedSchema(), SCOPE);
        @SuppressWarnings("unchecked")
        Map<String, Object> fields =
                (Map<String, Object>) resolve(wrapped, dump()).get("userFields");
        // Before the scope prefix both refs resolved at the root: the child start's userFields
        // were invisible (null), so card-selection code received an empty list.
        assertThat(fields.get("ori_cardList")).isEqualTo(List.of(card()));
        assertThat(fields.get("payCarList")).isEqualTo(List.of(card()));
    }

    @Test
    void topLevelSchemaKeepsLegacyRootResolution() {
        Object wrapped = IrMemoryAwareInputs.wrapIfNeeded(mixedSchema(), "");
        @SuppressWarnings("unchecked")
        Map<String, Object> fields =
                (Map<String, Object>) resolve(wrapped, dump()).get("userFields");
        assertThat(fields.get("ori_cardList")).isNull();
        assertThat(fields.get("payCarList")).isEqualTo(List.of(card()));
    }

    @Test
    void plainSchemaIsNotWrappedEvenInsideScope() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("userFields", new LinkedHashMap<>(Map.of("ori_cardList", "${node_start.userFields.ori_cardList}")));
        assertThat(IrMemoryAwareInputs.wrapIfNeeded(schema, SCOPE)).isSameAs(schema);
    }

    @Test
    void scopePrefixLeavesNonNodeRefsAndAlreadyPrefixedRefsUntouched() {
        assertThat(IrMemoryAwareInputs.applyScopePrefix("${MEMORY_VARIABLE.payCarList}", SCOPE))
                .isEqualTo("${MEMORY_VARIABLE.payCarList}");
        assertThat(IrMemoryAwareInputs.applyScopePrefix("${query}", SCOPE)).isEqualTo("${query}");
        assertThat(IrMemoryAwareInputs.applyScopePrefix("${sys}", SCOPE)).isEqualTo("${sys}");
        assertThat(IrMemoryAwareInputs.applyScopePrefix("${" + SCOPE + ".node_start.userFields.x}", SCOPE))
                .isEqualTo("${" + SCOPE + ".node_start.userFields.x}");
        assertThat(IrMemoryAwareInputs.applyScopePrefix("${node_175.userFields.x}", SCOPE))
                .isEqualTo("${" + SCOPE + ".node_175.userFields.x}");
    }

    @Test
    void childContextChainsScopePrefix() {
        IrAssembleContext root = IrAssembleContext.builder().workflowId("root").build();
        IrAssembleContext child = root.childScoped("child", "compositeA");
        IrAssembleContext grandChild = child.childScoped("grand", "compositeB");
        assertThat(root.scopePrefix()).isEmpty();
        assertThat(child.scopePrefix()).isEqualTo("compositeA");
        assertThat(grandChild.scopePrefix()).isEqualTo("compositeA.compositeB");
    }
}

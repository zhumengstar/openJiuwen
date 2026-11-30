/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Branch condition path stripping for Studio {@code node_*.userFields} refs.
 *
 * @since 0.1.2
 */
class ConditionEvaluatorStudioPathTest {
    private static final String COND = "(${node_start.userFields.loginFlag} != '1')";

    @Test
    void emptyUserFieldsUnresolvedRefThrows() {
        assertThatThrownBy(() -> ConditionEvaluator.matches(COND, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("field ref unresolved")
                .hasMessageContaining("loginFlag");
    }

    @Test
    void flatLoginFlagOneMakesNeqFalse() {
        assertThat(ConditionEvaluator.matches(COND, Map.of("loginFlag", "1"))).isFalse();
    }

    @Test
    void nestedNodeStartUserFieldsMakesNeqFalse() {
        assertThat(ConditionEvaluator.matches(
                        COND,
                        Map.of("node_start", Map.of("userFields", Map.of("loginFlag", "1")))))
                .isFalse();
    }

    @Test
    void startUserFieldsPrefixStillWorks() {
        assertThat(ConditionEvaluator.matches(
                        "(${start.userFields.loginFlag} != '1')", Map.of("loginFlag", "1")))
                .isFalse();
    }

    @Test
    void stripStudioFieldPrefixes() {
        assertThat(ConditionEvaluator.stripStudioFieldPrefixes("node_start.userFields.loginFlag"))
                .isEqualTo("loginFlag");
        assertThat(ConditionEvaluator.stripStudioFieldPrefixes("node_1756.systemFields.query"))
                .isEqualTo("query");
    }

    @Test
    void dualUpstreamSameFieldName_nestedBagsStayDistinct() {
        // Flat-only inject would collapse both sides onto status=A → false positive true.
        assertThat(ConditionEvaluator.matches(
                        "(${node_a.userFields.status} == ${node_b.userFields.status})",
                        Map.of("status", "A")))
                .isTrue();

        Map<String, Object> nestedDiff = new LinkedHashMap<>();
        nestedDiff.put("node_a", Map.of("userFields", Map.of("status", "A")));
        nestedDiff.put("node_b", Map.of("userFields", Map.of("status", "B")));
        assertThat(ConditionEvaluator.matches(
                        "(${node_a.userFields.status} == ${node_b.userFields.status})", nestedDiff))
                .isFalse();

        Map<String, Object> nestedSame = new LinkedHashMap<>();
        nestedSame.put("node_a", Map.of("userFields", Map.of("status", "A")));
        nestedSame.put("node_b", Map.of("userFields", Map.of("status", "A")));
        assertThat(ConditionEvaluator.matches(
                        "(${node_a.userFields.status} == ${node_b.userFields.status})", nestedSame))
                .isTrue();
    }
}

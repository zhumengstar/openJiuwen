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
 * H9 parity: unresolved {@code ${…}} field refs throw (oracle {@code EXPRESSION_EVAL_ERROR}),
 * never evaluate as empty string.
 *
 * @since 2026-09-28
 */
class ConditionEvaluatorUnresolvedRefTest {
    @Test
    void missingRef_eqEmptyWouldHaveMisrouted_nowThrows() {
        // Pre-H9: ${missing} == '' → true (wrong edge). Post-H9: abort.
        assertThatThrownBy(
                        () -> ConditionEvaluator.matches(
                                "(${node_x.userFields.missing} == '')", Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("field ref unresolved");
    }

    @Test
    void missingRef_neqLiteral_throws() {
        assertThatThrownBy(
                        () -> ConditionEvaluator.matches(
                                "(${node_x.userFields.missing} != 'x')", Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing");
    }

    @Test
    void missingRef_insideLength_throws() {
        assertThatThrownBy(
                        () -> ConditionEvaluator.matches(
                                "(length(${node_x.userFields.missing}) == 0)", Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing");
    }

    @Test
    void absentMemoryVariableEvaluatesAsNone() {
        // start 仅写入 schema 内的 memory key；表达式引用未设值的 memory 键时 Python 求值 None
        assertThat(ConditionEvaluator.matches(
                "(${MEMORY_VARIABLE.payee_ext.payeeStatus} == '1')", Map.of())).isFalse();
        assertThat(ConditionEvaluator.matches(
                "(${node_start.memory.payee_ext.payeeStatus} == '1')", Map.of())).isFalse();
        assertThat(ConditionEvaluator.matches(
                "(${MEMORY_VARIABLE.payee_ext.payeeStatus} != '1')", Map.of())).isTrue();
    }

    @Test
    void presentButNullIntermediateEvaluatesAsNone() {
        // start memory 中 payee_ext 存在但值为 null：Python 求值 None，不是引用缺失
        Map<String, Object> memory = new LinkedHashMap<>();
        memory.put("payee_ext", null);
        Map<String, Object> uf = Map.of("MEMORY_VARIABLE", memory);

        assertThat(ConditionEvaluator.matches(
                "(${MEMORY_VARIABLE.payee_ext.payeeStatus} == '1')", uf)).isFalse();
        assertThat(ConditionEvaluator.matches(
                "(${MEMORY_VARIABLE.payee_ext.payeeStatus} != '1')", uf)).isTrue();
    }
}

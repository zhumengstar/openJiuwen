/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowsetvariable;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * Python {@code LoopSetVariableComponent.generate_value} parity: unresolved {@code ${…}} refs
 * resolve to {@code null}, not the template literal (onsite Redis pollution).
 *
 * @since 2026-09-29
 */
class FlowSetVariableGenerateValueParityTest {
    @Test
    void unresolvedRef_returnsNull_notTemplateLiteral() {
        Object out =
                FlowSetVariableEngine.generateValue(
                        Map.of(),
                        Map.of(),
                        null,
                        "${node-start.userFields.LLM-sessionId}");
        assertThat(out).isNull();
    }

    @Test
    void unresolvedMemoryRef_returnsNull_notTemplateLiteral() {
        Object out =
                FlowSetVariableEngine.generateValue(
                        Map.of(), Map.of(), null, "${MEMORY_VARIABLE.LLMsessionId}");
        assertThat(out).isNull();
    }

    @Test
    void resolvedFromInputUserFields_returnsValue() {
        Object out =
                FlowSetVariableEngine.generateValue(
                        Map.of(),
                        Map.of("LLM-sessionId", "sess-1"),
                        null,
                        "${node_start.userFields.LLM-sessionId}");
        assertThat(out).isEqualTo("sess-1");
    }

    @Test
    void resolvedFromNodeScopedBag_returnsValue() {
        Object out =
                FlowSetVariableEngine.generateValue(
                        Map.of(),
                        Map.of(
                                "node_1752225185324",
                                Map.of("userFields", Map.of("classification_id", 1))),
                        null,
                        "${node_1752225185324.userFields.classification_id}");
        assertThat(out).isEqualTo(1);
    }

    @Test
    void plainLiteral_unchanged() {
        Object out = FlowSetVariableEngine.generateValue(Map.of(), Map.of(), null, "plain");
        assertThat(out).isEqualTo("plain");
    }
}

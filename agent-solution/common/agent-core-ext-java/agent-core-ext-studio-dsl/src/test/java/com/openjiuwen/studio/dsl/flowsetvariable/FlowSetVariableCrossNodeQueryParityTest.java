/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowsetvariable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.flowstart.FlowStartEngine;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * Onsite: setVariable right {@code ${node_start.systemFields.query}} must resolve from io_state
 * on resume when getGlobalState misses or returns blank.
 *
 * @since 2026-09-30
 */
class FlowSetVariableCrossNodeQueryParityTest {
    @Test
    void generateValue_systemFieldsQuery_fromIoStateDump_whenGlobalMiss() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState("node_start.systemFields.query")).thenReturn(null);
        when(session.dumpState())
                .thenReturn(
                        Map.of(
                                "io_state",
                                Map.of(
                                        "node_start",
                                        Map.of(
                                                "systemFields",
                                                Map.of("query", "我想要做一笔汇款")))));

        Object out =
                FlowSetVariableEngine.generateValue(
                        Map.of(),
                        Map.of(),
                        session,
                        "${node_start.systemFields.query}");
        assertThat(out).isEqualTo("我想要做一笔汇款");
    }

    @Test
    void generateValue_systemFieldsQuery_skipsBlankGlobal_usesIoState() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState("node_start.systemFields.query")).thenReturn("");
        when(session.getGlobalState("io_state"))
                .thenReturn(
                        Map.of(
                                "node_start",
                                Map.of(
                                        "systemFields",
                                        Map.of("query", "首轮查询"))));

        Object out =
                FlowSetVariableEngine.generateValue(
                        Map.of(), Map.of(), session, "${node_start.systemFields.query}");
        assertThat(out).isEqualTo("首轮查询");
    }

    @Test
    void priorStartQuery_readsNestedSystemFields() {
        Map<String, Object> io =
                Map.of(
                        "node_start",
                        Map.of("systemFields", Map.of("query", "keep-me"), "userFields", Map.of()));
        assertThat(FlowStartEngine.priorStartQuery(io)).contains("keep-me");
        assertThat(FlowStartEngine.priorStartQuery(Map.of())).isEmpty();
    }
}

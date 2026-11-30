/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.stream.TraceSchema;
import com.openjiuwen.core.session.tracer.TraceWorkflowSpan;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Unit tests for host-side TRACE → application-log formatting (canary greppable).
 *
 * @since 0.1.2
 */
class StudioDslIoTraceAppLogTest {
    private static final String CANARY = "IOLOGCANARY";

    @Test
    void formatMessage_includesCanaryAndLevelLabel() {
        TraceWorkflowSpan span = new TraceWorkflowSpan();
        span.setComponentId("node_start");
        span.setInvokeId("node_start");
        span.setInputs(Map.of("city", CANARY));
        span.setOutputs(Map.of("echo", CANARY));
        TraceSchema trace = new TraceSchema("workflow_trace", span);

        String infoLine = StudioDslIoTraceAppLog.formatMessage("INFO", trace);
        String debugLine = StudioDslIoTraceAppLog.formatMessage("DEBUG", trace);

        assertThat(infoLine)
                .contains("[studio-dsl][ioLog]")
                .contains("ioLogLevel=INFO")
                .contains(CANARY)
                .contains("node_start");
        assertThat(debugLine)
                .contains("ioLogLevel=DEBUG")
                .contains(CANARY);
        assertThat(infoLine).isNotEqualTo(debugLine);
    }

    @Test
    void levelLabel_prefersWorkflowThenNode() {
        assertThat(
                        StudioDslIoTraceAppLog.levelLabel(
                                new IrCrossCuttingConfig("wf", "debug", null, Map.of())))
                .isEqualTo("DEBUG");
        assertThat(
                        StudioDslIoTraceAppLog.levelLabel(
                                new IrCrossCuttingConfig(
                                        "wf",
                                        "OFF",
                                        null,
                                        Map.of(
                                                "n1",
                                                new IrCrossCuttingConfig.NodeCrossCutting(
                                                        "n1", "INFO", null, Map.of())))))
                .isEqualTo("INFO");
    }

    @Test
    void loggingIterator_emitsOnlyWhenEnabled() {
        TraceWorkflowSpan span = new TraceWorkflowSpan();
        span.setInputs(Map.of("city", CANARY));
        TraceSchema trace = new TraceSchema("workflow_trace", span);
        List<Object> chunks = List.of("other", trace);

        IrCrossCuttingConfig off = new IrCrossCuttingConfig("wf", "OFF", null, Map.of());
        Iterator<Object> offIt = StudioDslIoTraceAppLog.loggingIterator(chunks.iterator(), off);
        List<Object> offOut = new ArrayList<>();
        offIt.forEachRemaining(offOut::add);
        assertThat(offOut).containsExactly("other", trace);

        IrCrossCuttingConfig on = new IrCrossCuttingConfig("wf", "INFO", null, Map.of());
        Iterator<Object> onIt = StudioDslIoTraceAppLog.loggingIterator(chunks.iterator(), on);
        List<Object> onOut = new ArrayList<>();
        onIt.forEachRemaining(onOut::add);
        assertThat(onOut).containsExactly("other", trace);

        String line = StudioDslIoTraceAppLog.formatMessage("INFO", trace);
        assertThat(line).contains(CANARY);
    }
}

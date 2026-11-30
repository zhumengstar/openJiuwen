/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.stream.StreamMode;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Regression for FEAT-031 §4.2: {@code ioLogLevel} must drive TRACE request, not only assemble.
 *
 * @since 0.1.2
 */
class IrCrossCuttingIoTraceTest {
    /**
     * Blank / off levels must not force TRACE.
     */
    @Test
    void isEnabled_falseWhenLevelMissingOrOff() {
        assertThat(IrCrossCuttingIoTrace.isEnabled(null)).isFalse();
        assertThat(IrCrossCuttingIoTrace.isEnabled(cfg(null, Map.of()))).isFalse();
        assertThat(IrCrossCuttingIoTrace.isEnabled(cfg("OFF", Map.of()))).isFalse();
        assertThat(IrCrossCuttingIoTrace.isEnabled(cfg("none", Map.of()))).isFalse();
        assertThat(IrCrossCuttingIoTrace.ensureTraceModes(cfg("OFF", Map.of()), List.of(StreamMode.OUTPUT)))
                .containsExactly(StreamMode.OUTPUT)
                .doesNotContain(StreamMode.TRACE);
    }

    /**
     * Workflow DEBUG enables TRACE merge for hosts / Runner streaming.
     */
    @Test
    void ensureTraceModes_addsTraceWhenWorkflowDebug() {
        IrCrossCuttingConfig cfg = cfg("DEBUG", Map.of());
        assertThat(IrCrossCuttingIoTrace.isEnabled(cfg)).isTrue();
        assertThat(IrCrossCuttingIoTrace.ensureTraceModes(cfg, List.of(StreamMode.OUTPUT)))
                .containsExactly(StreamMode.OUTPUT, StreamMode.TRACE);
        assertThat(IrCrossCuttingIoTrace.ensureTraceModes(cfg, null))
                .contains(StreamMode.OUTPUT, StreamMode.TRACE);
    }

    /**
     * Node-level INFO alone is enough; TRACE is not duplicated when already present.
     */
    @Test
    void ensureTraceModes_respectsNodeLevelAndIdempotentTrace() {
        IrCrossCuttingConfig.NodeCrossCutting node =
                new IrCrossCuttingConfig.NodeCrossCutting("node_llm", "INFO", null, Map.of());
        IrCrossCuttingConfig cfg = new IrCrossCuttingConfig("wf", null, null, Map.of("node_llm", node));
        assertThat(IrCrossCuttingIoTrace.isEnabled(cfg)).isTrue();
        assertThat(IrCrossCuttingIoTrace.ensureTraceModes(cfg, List.of(StreamMode.OUTPUT)))
                .contains(StreamMode.TRACE);
        assertThat(
                        IrCrossCuttingIoTrace.ensureTraceModes(
                                cfg, List.of(StreamMode.OUTPUT, StreamMode.TRACE)))
                .containsExactly(StreamMode.OUTPUT, StreamMode.TRACE);
    }

    private static IrCrossCuttingConfig cfg(
            String workflowLevel, Map<String, IrCrossCuttingConfig.NodeCrossCutting> nodes) {
        return new IrCrossCuttingConfig("wf", workflowLevel, null, nodes);
    }
}

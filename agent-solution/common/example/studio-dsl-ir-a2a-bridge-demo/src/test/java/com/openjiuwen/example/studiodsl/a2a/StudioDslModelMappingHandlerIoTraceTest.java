/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.a2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.openjiuwen.core.application.workflow.WorkflowAgent;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.studio.dsl.ir.IrCrossCuttingConfig;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Unit tests for Handler TRACE wiring from IR {@code ioLogLevel}.
 *
 * @since 0.1.2
 */
class StudioDslModelMappingHandlerIoTraceTest {
    /**
     * DEBUG config causes Handler to request TRACE on streaming.
     */
    @Test
    void streamModesFor_addsTraceWhenDebugConfigured() {
        IrCrossCuttingConfig crossCutting =
                new IrCrossCuttingConfig("wf", "DEBUG", null, Map.of());
        StudioDslModelMappingHandler handler =
                new StudioDslModelMappingHandler(
                        mock(WorkflowAgent.class), IrModelMapping.empty(), crossCutting);
        assertThat(handler.streamModesFor(List.of(StreamMode.OUTPUT)))
                .containsExactly(StreamMode.OUTPUT, StreamMode.TRACE);
    }

    /**
     * OFF config leaves OUTPUT-only modes unchanged.
     */
    @Test
    void streamModesFor_keepsOutputOnlyWhenOff() {
        IrCrossCuttingConfig crossCutting =
                new IrCrossCuttingConfig("wf", "OFF", null, Map.of());
        StudioDslModelMappingHandler handler =
                new StudioDslModelMappingHandler(
                        mock(WorkflowAgent.class), IrModelMapping.empty(), crossCutting);
        assertThat(handler.streamModesFor(List.of(StreamMode.OUTPUT)))
                .containsExactly(StreamMode.OUTPUT)
                .doesNotContain(StreamMode.TRACE);
    }
}

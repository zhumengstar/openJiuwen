/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.openjiuwen.extensions.trajectory.OtlpSpanRecord;
import com.openjiuwen.extensions.trajectory.SpanRecordProcessor;
import com.openjiuwen.extensions.trajectory.TrajectoryObservability;
import com.openjiuwen.extensions.trajectory.TrajectoryRecordConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lifecycle tests for single-agent run-root spans.
 *
 * @since 0.2.5
 */
class AgentObservabilityTest {

    private final List<OtlpSpanRecord> finals = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() {
        AgentObservability.shutdownAgentObservability();
        ObservabilityRuntime.resetObservabilityDemands();
        TrajectoryObservability.shutdown();
    }

    @Test
    @SuppressWarnings("unchecked")
    void openAndCloseRunSpanProducesFinalTurnRecord() throws Exception {
        AgentObservability.syncAgentObservability(true);
        assertThat(TrajectoryObservability.isAvailable()).isTrue();
        SpanRecordProcessor processor = TrajectoryObservability.active()
                .getSpanRecordProcessor();
        processor.registerConsumer(new TrajectoryRecordConsumer() {
            @Override
            public void consume(OtlpSpanRecord record) {
                finals.add(record);
            }
        });

        AgentObservability.RunSpanHandle handle =
                AgentObservability.openAgentRunSpan("obs-session", "work", "req-1");
        assertThat(handle).isNotNull();

        AgentObservability.closeAgentRunSpan(handle, "obs-session", "done");
        assertThat(finals).hasSize(1);
        JsonNode span = com.openjiuwen.swarm.common.Json.MAPPER
                .readTree(finals.get(0).otlpJson())
                .at("/resourceSpans/0/scopeSpans/0/spans/0");
        assertThat(span.get("name").asText()).isEqualTo("agent.work.obs-session");
        assertThat(span.get("kind").asInt()).isEqualTo(2);
    }

    @Test
    void openRunSpanReturnsNullWhenObservabilityDisabled() {
        AgentObservability.shutdownAgentObservability();
        AgentObservability.RunSpanHandle handle =
                AgentObservability.openAgentRunSpan("off-session", "work", "req-1");
        assertThat(handle).isNull();
    }

    @Test
    void createTrajectoryRailMatchesObservabilityState() {
        AgentObservability.shutdownAgentObservability();
        com.openjiuwen.extensions.trajectory.TrajectoryRail rail =
                AgentObservability.createTrajectoryRail();
        // The rail syncs observability on demand: it is non-null exactly when
        // the trajectory runtime could be activated (config/environment dependent).
        assertThat(rail != null)
                .isEqualTo(com.openjiuwen.extensions.trajectory.TrajectoryObservability
                        .isAvailable());
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.wire.gateway_push;

import com.openjiuwen.swarm.common.trajectory.TrajectoryCommit;
import com.openjiuwen.swarm.common.trajectory.TrajectoryCommitHub;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests the trajectory commit to server-push frame wiring.
 *
 * @since 0.2.5
 */
class TrajectoryPushWiringTest {

    private final List<Map<String, Object>> pushed = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() {
        TrajectoryCommitHub.setListener(null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void commitBecomesTraceUpdatedServerPushFrame() throws Exception {
        new TrajectoryPushWiring().trajectoryCommitHintRunner(pushed::add)
                .run(new DefaultApplicationArguments(new String[0]));

        TrajectoryCommitHub.dispatch(new TrajectoryCommit(
                "push-session", "a".repeat(32), 7L, 2L, "epoch-1", "final"));

        assertThat(pushed).hasSize(1);
        Map<String, Object> wire = pushed.get(0);
        Map<String, Object> metadata = (Map<String, Object>) wire.get("metadata");
        assertThat(metadata).isNotNull();
        assertThat(Boolean.TRUE.equals(metadata.get(
                com.openjiuwen.swarm.common.e2a.E2AConstants.E2A_WIRE_SERVER_PUSH_KEY)))
                .isTrue();
        assertThat(wire.get("session_id")).isEqualTo("push-session");

        com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk decoded =
                com.openjiuwen.swarm.common.e2a.WireCodec.parseAgentServerWireChunk(wire);
        Map<String, Object> payload = decoded.getPayload();
        assertThat(payload).isNotNull();
        assertThat(payload.get("event_type")).isEqualTo("trace.updated");
        assertThat(payload.get("session_id")).isEqualTo("push-session");
        assertThat(payload.get("trace_id")).isEqualTo("a".repeat(32));
        assertThat(((Number) payload.get("revision")).longValue()).isEqualTo(7L);
        assertThat(((Number) payload.get("frame_seq")).longValue()).isEqualTo(2L);
        assertThat(payload.get("store_epoch")).isEqualTo("epoch-1");
        assertThat(payload.get("lifecycle")).isEqualTo("final");
    }

    @Test
    void hubWithoutListenerIsNoop() {
        TrajectoryCommitHub.setListener(null);
        TrajectoryCommitHub.dispatch(new TrajectoryCommit("s", "t", 1L, 0L, "e", "final"));
        assertThat(new ArrayList<>(pushed)).isEmpty();
    }
}

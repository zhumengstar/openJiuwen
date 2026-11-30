/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.wire.gateway_push;

import com.openjiuwen.swarm.common.trajectory.TrajectoryCommit;
import com.openjiuwen.swarm.common.trajectory.TrajectoryCommitHub;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Wires trajectory store commits to the Gateway push transport.
 *
 * <p>Mirrors the Python {@code trajectory_gateway_hint_bridge}: every persisted
 * batch becomes a {@code trace.updated} server-push frame. The hint is only a
 * watermark — browsers fetch new data over the trajectory HTTP routes.</p>
 *
 * @since 0.2.5
 */
@Configuration
public class TrajectoryPushWiring {

    /**
     * Register the process-wide trajectory commit listener.
     *
     * @param transport gateway push transport
     * @return runner performing the registration
     */
    @Bean
    public ApplicationRunner trajectoryCommitHintRunner(GatewayPushTransport transport) {
        return (ApplicationArguments args) -> TrajectoryCommitHub.setListener(
                commit -> transport.sendPush(
                        BuildServerPushWire.buildServerPushWire(pushMessage(commit))));
    }

    private static Map<String, Object> pushMessage(TrajectoryCommit commit) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", "trace.updated");
        payload.put("session_id", commit.sessionId());
        payload.put("trace_id", commit.traceId());
        payload.put("revision", commit.revision());
        payload.put("frame_seq", commit.frameSeq());
        payload.put("store_epoch", commit.storeEpoch());
        payload.put("lifecycle", commit.lifecycle());
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("request_id", "trajectory-" + commit.sessionId());
        message.put("channel_id", "web");
        message.put("session_id", commit.sessionId());
        message.put("payload", payload);
        message.put("is_complete", Boolean.FALSE);
        return message;
    }
}

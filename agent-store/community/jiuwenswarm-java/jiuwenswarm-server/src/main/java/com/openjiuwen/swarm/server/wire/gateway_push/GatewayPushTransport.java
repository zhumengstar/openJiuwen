/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.wire.gateway_push;

import java.util.Map;

/**
 * AgentServer → Gateway downstream push abstraction.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/gateway_push/transport.py:GatewayPushTransport}.
 * The protocol has a single async method
 * ({@link #sendPush}) that delivers a server-push frame to the
 * Gateway. The default Java implementation
 * ({@link WebSocketGatewayPushTransport}) talks to the
 * {@code AgentWebSocketServer} via the in-process singleton — matching
 * the Python default where the AgentWebSocketServer exposes
 * {@code AgentWebSocketServer.get_instance().send_push(msg)}.
 *
 * <p>This is the {@code adapted-java} equivalent of the Python
 * {@code @runtime_checkable Protocol} — no runtime structural check
 * (Java doesn't have it), but the interface signature is preserved
 * exactly.
 *
 * @since 0.2.5
 */
public interface GatewayPushTransport {

    /**
     * Send one server-push frame to the Gateway. The input shape is
     * the same as {@code AgentWebSocketServer.send_push} in Python.
     *
     * @param msg the push frame (request_id, channel_id, response_kind,
     *            body, etc.). May be {@code null} (no-op).
     */
    void sendPush(Map<String, Object> msg);
}

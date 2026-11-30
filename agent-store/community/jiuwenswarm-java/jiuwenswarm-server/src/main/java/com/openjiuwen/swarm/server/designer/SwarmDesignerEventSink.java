/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.designer;

import com.openjiuwen.swarm.server.designer.event.DesignerEventSink;
import com.openjiuwen.swarm.server.designer.schema.DesignerExecutionRun;
import com.openjiuwen.swarm.server.designer.schema.DesignerGraph;
import com.openjiuwen.swarm.server.designer.schema.DesignerNodeActivity;
import com.openjiuwen.swarm.server.e2a.E2AWireHandler;
import com.openjiuwen.swarm.server.wire.gateway_push.BuildServerPushWire;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pushes core designer events through the E2A server push channel.
 *
 * @since 2026-11-06
 */
@Component
public class SwarmDesignerEventSink implements DesignerEventSink {

    private final ObjectProvider<E2AWireHandler> handlerProvider;

    /**
     * Create the sink.
     *
     * @param handlerProvider lazy E2A handler provider
     */
    public SwarmDesignerEventSink(ObjectProvider<E2AWireHandler> handlerProvider) {
        this.handlerProvider = handlerProvider;
    }

    @Override
    public void onRunUpdated(String sessionId, DesignerExecutionRun run) {
        publish(sessionId, "designer.run.updated", Map.of("run", run));
    }

    @Override
    public void onNodeUpdated(String sessionId, DesignerExecutionRun run, String nodeId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("run", run);
        payload.put("node_id", nodeId);
        publish(sessionId, "designer.node.updated", payload);
    }

    @Override
    public void onGraphUpdated(String sessionId, DesignerGraph graph) {
        publish(sessionId, "designer.graph.updated", Map.of("graph", graph));
    }

    @Override
    public void onLeaderActivity(String sessionId, DesignerNodeActivity activity) {
        publish(sessionId, "designer.leader.activity", Map.of("activity", activity));
    }

    private void publish(String sessionId, String eventType, Map<String, Object> fields) {
        E2AWireHandler handler = handlerProvider.getIfAvailable();
        if (handler == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", eventType);
        payload.put("session_id", sessionId);
        payload.putAll(fields);
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("request_id", "designer-" + eventType);
        message.put("channel_id", "web");
        message.put("session_id", sessionId);
        message.put("payload", payload);
        message.put("is_complete", false);
        handler.sendPush(BuildServerPushWire.buildServerPushWire(message));
    }
}

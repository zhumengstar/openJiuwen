/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.wire.gateway_push;

import com.openjiuwen.swarm.server.e2a.E2AWireHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Default {@link GatewayPushTransport} — pushes via the in-process
 * AgentWebSocketServer singleton.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/gateway_push/transport.py:WebSocketGatewayPushTransport}.
 * In the Java port the in-process AgentWebSocketServer is the Spring
 * {@code E2AWireHandler} registered on path {@code /ws}; we look it
 * up via dependency injection so this class stays free of
 * compile-time circular references on the server bootstrap module.
 *
 * <p>The injected reference is {@link Lazy} so the gateway can
 * construct this transport before the WebSocket handler has finished
 * initialising. {@link #sendPush(Map)} dispatches the push through
 * reflection on the public {@code sendPush(Map)} method, so a future
 * refactor that renames the method on the handler side is caught at
 * the first call rather than at server start.
 *
 * @since 0.2.5
 */
@Component
public final class WebSocketGatewayPushTransport implements GatewayPushTransport {

    private static final Logger LOG = LoggerFactory.getLogger(WebSocketGatewayPushTransport.class);

    private final E2AWireHandler handler;

    @Autowired
    public WebSocketGatewayPushTransport(@Lazy E2AWireHandler handler) {
        this.handler = handler;
    }

    /**
     * Test-only constructor that accepts a stub. Mirrors the Python
     * unit-test override of {@code AgentWebSocketServer.get_instance}.
     */
    WebSocketGatewayPushTransport(E2AWireHandler handler, boolean test) {
        this.handler = handler;
    }

    @Override
    public void sendPush(Map<String, Object> msg) {
        if (msg == null) {
            return;
        }
        if (handler == null) {
            LOG.warn("WebSocketGatewayPushTransport: AgentWebSocketServer not yet registered");
            return;
        }
        try {
            Method method = handler.getClass().getMethod("sendPush", Map.class);
            Object result = method.invoke(handler, msg);
            if (result instanceof CompletableFuture<?> future) {
                future.exceptionally(ex -> {
                    LOG.warn("WebSocketGatewayPushTransport: sendPush future failed: {}",
                            ex.getMessage());
                    return null;
                });
            }
        } catch (NoSuchMethodException | IllegalAccessException ex) {
            LOG.warn("WebSocketGatewayPushTransport: sendPush method missing: {}", ex.getMessage());
        } catch (InvocationTargetException ex) {
            LOG.warn("WebSocketGatewayPushTransport: sendPush threw: {}", ex.getTargetException().getMessage());
        }
    }
}

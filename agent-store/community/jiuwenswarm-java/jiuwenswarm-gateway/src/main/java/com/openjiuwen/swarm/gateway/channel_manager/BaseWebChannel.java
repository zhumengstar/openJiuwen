/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Base class for WebSocket-based channels.
 *
 * <p>Mirrors Python's {@code BaseWebChannel(BaseChannel)} from
 * {@code jiuwenswarm.gateway.channel_manager.base}. Adds connect/disconnect hook lists so the
 * gateway can register callbacks fired when a WebSocket client connects or disconnects.
 *
 * <p>Subclasses (e.g. {@code WebChannel}, {@code GatewayServer}) extend this instead of
 * {@link BaseChannel} directly when they manage WebSocket connections.
 *
 * @since 0.2.5
 */
public abstract class BaseWebChannel extends BaseChannel {

    /** Connect hooks: fired (with the websocket session) when a client connects. */
    private final List<Consumer<Object>> connectHooks = new ArrayList<>();

    /** Disconnect hooks: fired (with the websocket session) when a client disconnects. */
    private final List<Consumer<Object>> disconnectHooks = new ArrayList<>();

    /**
     * @param config channel config (opaque)
     * @param router message router
     * @since 0.2.5
     */
    protected BaseWebChannel(Object config, RobotMessageRouter router) {
        super(config, router);
    }

    /**
     * Register a callback fired when a WebSocket client connects.
     *
     * @param callback connect hook (receives the ws session object)
     * @since 0.2.5
     */
    public void onConnect(Consumer<Object> callback) {
        if (callback != null) {
            connectHooks.add(callback);
        }
    }

    /**
     * Register a callback fired when a WebSocket client disconnects.
     *
     * @param callback disconnect hook (receives the ws session object)
     * @since 0.2.5
     */
    public void onDisconnect(Consumer<Object> callback) {
        if (callback != null) {
            disconnectHooks.add(callback);
        }
    }

    /**
     * Fire all registered connect hooks for the given session.
     *
     * @param ws the websocket session object
     * @since 0.2.5
     */
    protected void fireConnectHooks(Object ws) {
        for (Consumer<Object> hook : connectHooks) {
            try {
                hook.accept(ws);
            } catch (Exception e) {
                // Hook failures must not break connection handling.
            }
        }
    }

    /**
     * Fire all registered disconnect hooks for the given session.
     *
     * @param ws the websocket session object
     * @since 0.2.5
     */
    protected void fireDisconnectHooks(Object ws) {
        for (Consumer<Object> hook : disconnectHooks) {
            try {
                hook.accept(ws);
            } catch (Exception e) {
                // Hook failures must not break disconnection handling.
            }
        }
    }

    /**
     * @return the list of registered connect hooks (for inspection/testing)
     * @since 0.2.5
     */
    protected List<Consumer<Object>> getConnectHooks() {
        return connectHooks;
    }

    /**
     * @return the list of registered disconnect hooks (for inspection/testing)
     * @since 0.2.5
     */
    protected List<Consumer<Object>> getDisconnectHooks() {
        return disconnectHooks;
    }
}

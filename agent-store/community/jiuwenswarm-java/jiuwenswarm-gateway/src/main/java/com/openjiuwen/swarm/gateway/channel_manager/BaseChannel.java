/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager;

import com.openjiuwen.swarm.common.schema.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Abstract base class for inbound channels.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.channel_manager.base.BaseChannel(ABC)}. Subclasses
 * (FeishuChannel, WebChannel, etc.) implement {@link #start()}, {@link #stop()}, and {@link #send(Message)}; the
 * concrete channel-id and message-callback registration ({@code channel_id}, {@code on_message}) live on the subclass
 * (the Python {@code BaseChannel} itself uses {@code self.name} as the channel id).
 *
 * @since 0.2.0
 */
public abstract class BaseChannel {

    private static final Logger LOG = LoggerFactory.getLogger(BaseChannel.class);

    /** Channel name (mirrors Python class attribute {@code name = "base"}; subclasses override). */
    protected String name = "base";

    /** Channel config (opaque — mirrors Python {@code config: Any}). */
    protected Object config;

    /** Router for inbound/outbound message dispatch. */
    protected RobotMessageRouter bus;

    /** Lifecycle flag. */
    protected volatile boolean running = false;

    /**
     * @param config channel config (opaque)
     * @param router message router
     * @since 0.2.0
     */
    protected BaseChannel(Object config, RobotMessageRouter router) {
        this.config = config;
        this.bus = router;
    }

    /**
     * Start the channel (mirrors Python {@code async def start}). Implementations should set {@link #running}
     * to {@code true} and begin accepting connections.
     *
     * @return a future that completes when the channel is ready
     * @since 0.2.0
     */
    public abstract CompletableFuture<Void> start();

    /**
     * Stop the channel (mirrors Python {@code async def stop}).
     *
     * @return a future that completes when the channel is stopped
     * @since 0.2.0
     */
    public abstract CompletableFuture<Void> stop();

    /**
     * Send an outbound robot message through this channel (mirrors Python {@code async def send}).
     *
     * <p>The Python base provides a concrete default that logs a warning and drops the message;
     * subclasses override to actually deliver. The V2 signature also accepts an optional
     * {@code routing_target} (see {@link #send(Message, Object)}).
     *
     * @param msg outbound message
     * @return a future that completes when the message is sent
     * @since 0.2.0
     */
    public CompletableFuture<Void> send(Message msg) {
        String channelId = getName();
        String msgId = msg != null ? String.valueOf(msg.getId()) : "";
        LOG.warn("[{}] send() not implemented, message dropped: id={}", channelId, msgId);
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Send an outbound robot message with an optional routing target (V2 signature).
     *
     * <p>Mirrors Python's {@code send(msg, *, routing_target=None)}. The default implementation
     * ignores the routing target and delegates to {@link #send(Message)}; channels that support
     * V2 routing keys override this.
     *
     * @param msg           outbound message
     * @param routingTarget optional routing target (nullable; type depends on the channel)
     * @return a future that completes when the message is sent
     * @since 0.2.5
     */
    public CompletableFuture<Void> send(Message msg, Object routingTarget) {
        return send(msg);
    }

    /**
     * Check whether a sender is allowed to interact with this channel.
     *
     * <p>Mirrors Python {@code def is_allowed}. Reads {@code allow_from} from the config (via
     * reflection or map lookup). If no allowlist is configured, everyone is allowed. Otherwise the
     * sender id is checked for direct membership first, then split on {@code "|"} and each part
     * checked — matching the Python semantics where a composite sender id like
     * {@code "web|admin"} is decomposed.
     *
     * @param senderId sender id
     * @return {@code true} if the sender is allowed (or if no allowlist is configured)
     * @since 0.2.0
     */
    public boolean isAllowed(String senderId) {
        List<?> allowFrom = null;
        if (config != null) {
            try {
                allowFrom = (List<?>) config.getClass().getMethod("getAllowFrom").invoke(config);
            } catch (Exception ignored) {
                // Fall back to reflective field access for map-shaped config
                if (config instanceof Map<?, ?> m) {
                    Object v = m.get("allow_from");
                    if (v instanceof List<?> l) {
                        allowFrom = l;
                    }
                }
            }
        }
        if (allowFrom == null || allowFrom.isEmpty()) {
            return true;
        }
        String senderStr = String.valueOf(senderId);
        // Direct membership check first (mirrors Python: if sender_str in allow_list)
        for (Object allowed : allowFrom) {
            if (String.valueOf(allowed).equals(senderStr)) {
                return true;
            }
        }
        // Then split the sender id on "|" and check each part (mirrors Python: if "|" in sender_str)
        if (senderStr.contains("|")) {
            for (String part : senderStr.split("\\|")) {
                if (!part.isEmpty()) {
                    for (Object allowed : allowFrom) {
                        if (String.valueOf(allowed).equals(part)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /**
     * Build a {@link Message} from a raw chat input and route it to the bus (mirrors Python
     * {@code async def _handle_message}).
     *
     * @param chatId chat id (used as both message id and session id, mirroring Python)
     * @param content text content
     * @param metadata optional metadata (nullable)
     * @since 0.2.0
     */
    public void handleMessage(String chatId, String content, Map<String, Object> metadata) {
        Message msg = new Message(chatId, "req", name, String.valueOf(chatId),
                Map.of("content", content), System.currentTimeMillis() / 1000.0, true);
        msg.setMetadata(metadata);
        bus.routeUserMessage(msg);
    }

    /** @return whether the channel is currently running. */
    public boolean isRunning() {
        return running;
    }

    /**
     * @return the channel's name (used as channel id by the base implementation)
     * @since 0.2.0
     */
    public String getName() {
        return name;
    }
}

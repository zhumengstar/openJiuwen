/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager;

import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.concurrent.Threads;
import com.openjiuwen.swarm.gateway.message_handler.MessageHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * Channel manager that owns the channel registry and dispatches outbound robot messages.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.channel_manager.channel_manager.ChannelManager}. In Python this is
 * an ABC, but its abstract methods ({@code start}/{@code stop}) are not channel-manager-level in Java — channel
 * lifecycle lives on {@link BaseChannel}. The Java class is concrete and instantiated directly by
 * {@code AppGateway} (mirroring Python's {@code ChannelManager(message_handler, config=...)}).
 *
 * @since 0.2.0
 */
public class ChannelManager {

    private static final Logger LOG = LoggerFactory.getLogger(ChannelManager.class);

    protected final MessageHandler messageHandler;
    protected final Map<String, BaseChannel> channels = new ConcurrentHashMap<>();
    private final List<BaseChannel> lifecycleOrder = Collections.synchronizedList(new ArrayList<>());
    protected Thread dispatchThread;
    protected volatile boolean running = false;
    protected final Map<String, Object> config;
    protected BiFunction<Map<String, Object>, CompletableFuture<Void>, CompletableFuture<Void>> onConfigUpdated;
    protected final Set<String> pendingChannelRestart = ConcurrentHashMap.newKeySet();

    /**
     * @param messageHandler message handler
     * @param config config map (nullable → empty)
     * @param onConfigUpdated config-updated callback (nullable)
     * @since 0.2.0
     */
    public ChannelManager(MessageHandler messageHandler, Map<String, Object> config,
            BiFunction<Map<String, Object>, CompletableFuture<Void>, CompletableFuture<Void>> onConfigUpdated) {
        this.messageHandler = messageHandler;
        this.config = new LinkedHashMap<>(config != null ? config : Map.of());
        this.onConfigUpdated = onConfigUpdated;
    }

    /**
     * Convenience constructor without a config-updated callback.
     *
     * @param messageHandler message handler
     * @param config config map (nullable → empty)
     * @since 0.2.5
     */
    public ChannelManager(MessageHandler messageHandler, Map<String, Object> config) {
        this(messageHandler, config, null);
    }

    /**
     * Mark a channel as needing restart.
     *
     * @param channelId channel id
     * @since 0.2.0
     */
    public void markChannelRestartPending(String channelId) {
        pendingChannelRestart.add(channelId);
    }

    /**
     * Drain and return the set of channels pending restart.
     *
     * @since 0.2.0
     */
    public Set<String> popChannelRestartPending() {
        Set<String> out = new HashSet<>(pendingChannelRestart);
        pendingChannelRestart.clear();
        return out;
    }

    /**
     * Inbound message callback: forward a channel message to the message handler.
     *
     * @param msg inbound message
     * @since 0.2.0
     */
    public void onChannelMessage(Message msg) {
        if (!channels.containsKey(msg.getChannelId())) {
            LOG.warn("no channel registered for channel_id={}", msg.getChannelId());
            return;
        }
        messageHandler.handleMessage(msg);
    }

    /**
     * Register a channel and wire its inbound callback to {@link #onChannelMessage(Message)}.
     *
     * @param channel channel
     * @since 0.2.0
     */
    public void registerChannel(BaseChannel channel) {
        registerChannel(channel.getName(), channel);
    }

    /** Register a channel under an explicit wire id (for multi-route transports). */
    public void registerChannel(String channelId, BaseChannel channel) {
        if (channelId == null || channelId.isBlank() || channel == null) {
            throw new IllegalArgumentException("channel id and channel are required");
        }
        BaseChannel previous = channels.putIfAbsent(channelId, channel);
        if (previous != null && previous != channel) {
            throw new IllegalStateException("channel already registered: " + channelId);
        }
        synchronized (lifecycleOrder) {
            if (lifecycleOrder.stream().noneMatch(existing -> existing == channel)) lifecycleOrder.add(channel);
        }
    }

    /**
     * Register a channel with a custom inbound callback.
     *
     * @param channel channel
     * @param onMessage inbound message callback
     * @since 0.2.0
     */
    public void registerChannelWithInbound(BaseChannel channel, Consumer<Message> onMessage) {
        registerChannel(channel);
    }

    /**
     * Register an external (non-{@link BaseChannel}) channel.
     *
     * @param channelId channel id
     * @param channel opaque channel object
     * @since 0.2.0
     */
    public void registerExternalChannel(String channelId, Object channel) {
        // External channels are tracked separately by concrete subclasses.
    }

    /**
     * Deliver a message directly to the message handler (bypassing the channel registry).
     *
     * @param msg message
     * @since 0.2.0
     */
    public void deliverToMessageHandler(Message msg) {
        messageHandler.handleMessage(msg);
    }

    /**
     * Remove a channel from the registry.
     *
     * @param channelId channel id
     * @since 0.2.0
     */
    public void unregisterChannel(String channelId) {
        BaseChannel removed = channels.remove(channelId);
        if (removed != null && channels.values().stream().noneMatch(channel -> channel == removed)) {
            lifecycleOrder.removeIf(channel -> channel == removed);
        }
    }

    /**
     * @param channelId channel id
     * @return the channel, or {@code null}
     * @since 0.2.0
     */
    public BaseChannel getChannel(String channelId) {
        return channels.get(channelId);
    }

    /**
     * @return list of currently-enabled channel ids
     * @since 0.2.0
     */
    public List<String> getEnabledChannels() {
        return List.copyOf(channels.keySet());
    }

    /**
     * Get the config map for a channel (empty if not configured).
     *
     * @param channelId channel id
     * @return channel config map
     * @since 0.2.0
     */
    public Map<String, Object> getConf(String channelId) {
        Object v = config.get(channelId);
        if (v instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) m;
            return typed;
        }
        return Map.of();
    }

    /**
     * Update a single channel's config and notify the callback.
     *
     * @param channelId channel id
     * @param newConf new config
     * @since 0.2.0
     */
    public CompletableFuture<Void> setConf(String channelId, Map<String, Object> newConf) {
        config.put(channelId, newConf);
        if (onConfigUpdated != null) {
            return onConfigUpdated.apply(config, new CompletableFuture<>());
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Replace the entire config map.
     *
     * @param newConf new config
     * @since 0.2.0
     */
    public CompletableFuture<Void> setConfig(Map<String, Object> newConf) {
        config.clear();
        config.putAll(newConf);
        if (onConfigUpdated != null) {
            return onConfigUpdated.apply(config, new CompletableFuture<>());
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Set the config-updated callback.
     *
     * @param callback callback (nullable)
     * @since 0.2.0
     */
    public void setConfigCallback(
            BiFunction<Map<String, Object>, CompletableFuture<Void>, CompletableFuture<Void>> callback) {
        this.onConfigUpdated = callback;
    }

    /**
     * Dispatch outbound robot messages to their target channels (mirrors Python
     * {@code async def _dispatch_robot_messages}).
     *
     * <p>Python loops {@code while self._running} calling {@code await consume(timeout=1.0)}; Java surfaces this
     * as a blocking loop that the caller runs on a dedicated thread.
     *
     * @since 0.2.0
     */
    public void dispatchRobotMessages() {
        running = true;
        while (running) {
            Message msg = messageHandler.consumeRobotMessages(1, TimeUnit.SECONDS);
            if (msg == null) {
                continue;
            }
            BaseChannel channel = channels.get(msg.getChannelId());
            if (channel == null) {
                LOG.warn("no channel for outbound message channel_id={}", msg.getChannelId());
                continue;
            }
            try {
                channel.send(msg).join();
            } catch (Exception e) {
                LOG.warn("failed to send message to channel_id={}: {}", msg.getChannelId(), e.getMessage());
            }
        }
    }

    /**
     * Start the dispatch loop on a daemon thread (mirrors Python {@code async def start_dispatch}).
     *
     * @since 0.2.0
     */
    public void startDispatch() {
        if (running) return;
        running = true;
        dispatchThread = Threads.startDaemon("channel-manager-dispatch", this::dispatchRobotMessages);
    }

    /**
     * Stop the dispatch loop (mirrors Python {@code async def stop_dispatch}).
     *
     * @since 0.2.0
     */
    public void stopDispatch() {
        running = false;
        if (dispatchThread != null) {
            dispatchThread.interrupt();
            try {
                dispatchThread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            dispatchThread = null;
        }
    }

    /** Start every registered transport in deterministic registration order, then dispatch. */
    public CompletableFuture<Void> start() {
        return startChannels().thenRun(this::startDispatch);
    }

    /** Start registered transports without starting the dispatch loop. */
    public CompletableFuture<Void> startChannels() {
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        List<BaseChannel> snapshot;
        synchronized (lifecycleOrder) { snapshot = List.copyOf(lifecycleOrder); }
        for (BaseChannel channel : snapshot) {
            chain = chain.thenCompose(ignored -> channel.start());
        }
        return chain;
    }

    /** Stop dispatch, then transports in strict reverse registration order. */
    public CompletableFuture<Void> stop() {
        stopDispatch();
        return stopChannels();
    }

    /** Stop registered transports in reverse registration order. */
    public CompletableFuture<Void> stopChannels() {
        List<BaseChannel> snapshot;
        synchronized (lifecycleOrder) { snapshot = new ArrayList<>(lifecycleOrder); }
        Collections.reverse(snapshot);
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        Set<BaseChannel> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (BaseChannel channel : snapshot) {
            if (!seen.add(channel)) continue;
            chain = chain.thenCompose(ignored -> channel.stop().exceptionally(error -> {
                LOG.warn("failed to stop channel {}: {}", channel.getName(), error.getMessage());
                return null;
            }));
        }
        return chain;
    }
}

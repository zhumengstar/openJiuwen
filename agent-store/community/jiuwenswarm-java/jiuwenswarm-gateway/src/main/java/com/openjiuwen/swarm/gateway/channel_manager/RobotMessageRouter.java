/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager;

import com.openjiuwen.swarm.common.schema.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

/**
 * In-process message router that ferries {@link Message} instances between inbound user input and outbound robot
 * replies, and dispatches robot messages to per-channel subscribers.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.channel_manager.base.RobotMessageRouter} class. Python uses
 * {@code asyncio.Queue} and {@code Awaitable} callbacks; Java uses {@link LinkedBlockingQueue} and
 * {@link java.util.function.BiFunction} that returns a {@link java.util.concurrent.CompletableFuture}.
 *
 * @since 0.2.0
 */
public class RobotMessageRouter {

    private static final Logger LOG = LoggerFactory.getLogger(RobotMessageRouter.class);

    private final LinkedBlockingQueue<Message> userMessages = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<Message> robotMessages = new LinkedBlockingQueue<>();
    private final Map<String, List<BiFunction<String, Message, java.util.concurrent.CompletableFuture<Void>>>>
            channelSubscriptions = new ConcurrentHashMap<>();
    private volatile boolean active = false;

    /**
     * Enqueue an inbound user message (mirrors {@code async def route_user_message}).
     *
     * @param msg inbound message
     * @since 0.2.0
     */
    public void routeUserMessage(Message msg) {
        userMessages.offer(msg);
    }

    /**
     * Block until an inbound user message is available (mirrors {@code async def wait_for_user_message}).
     *
     * @return the next inbound message
     * @throws InterruptedException if the thread is interrupted while waiting
     * @since 0.2.0
     */
    public Message waitForUserMessage() throws InterruptedException {
        return userMessages.take();
    }

    /**
     * Enqueue an outbound robot message (mirrors {@code async def queue_robot_message}).
     *
     * @param msg outbound message
     * @since 0.2.0
     */
    public void queueRobotMessage(Message msg) {
        robotMessages.offer(msg);
    }

    /**
     * Block until an outbound robot message is available (mirrors {@code async def wait_for_robot_message}).
     *
     * @return the next outbound message
     * @throws InterruptedException if the thread is interrupted while waiting
     * @since 0.2.0
     */
    public Message waitForRobotMessage() throws InterruptedException {
        return robotMessages.take();
    }

    /**
     * Register a per-channel subscription callback.
     *
     * @param channel channel id
     * @param callback callback receiving {@code (channel, msg)} and returning a future
     * @since 0.2.0
     */
    public void registerChannelSubscription(String channel,
            BiFunction<String, Message, java.util.concurrent.CompletableFuture<Void>> callback) {
        channelSubscriptions.computeIfAbsent(channel, k -> new ArrayList<>()).add(callback);
    }

    /**
     * Dispatch queued robot messages to per-channel subscribers (mirrors {@code async def dispatch_robot_messages}).
     *
     * <p>Python loops indefinitely until {@code self._is_active} is cleared; Java surfaces this as a blocking loop
     * that the caller runs on a dedicated thread. Each message is delivered to every subscriber registered for its
     * {@code channel_id} in turn.
     *
     * @since 0.2.0
     */
    public void dispatchRobotMessages() {
        active = true;
        while (active) {
            Message msg;
            try {
                msg = robotMessages.poll(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (msg == null) {
                continue;
            }
            String cid = msg.getChannelId();
            List<BiFunction<String, Message, java.util.concurrent.CompletableFuture<Void>>> subs =
                    channelSubscriptions.get(cid);
            if (subs == null || subs.isEmpty()) {
                LOG.debug("no subscription for channel_id={}", cid);
                continue;
            }
            for (BiFunction<String, Message, java.util.concurrent.CompletableFuture<Void>> sub : subs) {
                try {
                    sub.apply(cid, msg).join();
                } catch (Exception e) {
                    LOG.warn("channel subscription dispatch failed for channel_id={}: {}", cid, e.getMessage());
                }
            }
        }
        LOG.debug("robot-message dispatch stopped");
    }

    /**
     * Stop the dispatch loop (mirrors {@code def stop}).
     *
     * @since 0.2.0
     */
    public void stop() {
        active = false;
    }

    /**
     * @return the number of pending inbound user messages
     * @since 0.2.0
     */
    public int getPendingIncomingCount() {
        return userMessages.size();
    }

    /**
     * @return the number of pending outbound robot messages
     * @since 0.2.0
     */
    public int getPendingOutgoingCount() {
        return robotMessages.size();
    }
}

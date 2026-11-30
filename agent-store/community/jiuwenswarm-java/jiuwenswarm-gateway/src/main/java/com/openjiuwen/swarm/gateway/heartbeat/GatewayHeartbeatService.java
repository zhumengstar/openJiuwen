/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.heartbeat;

import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.concurrent.Threads;
import com.openjiuwen.swarm.common.e2a.GatewayNormalize;
import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.gateway.message_handler.MessageHandler;
import com.openjiuwen.swarm.gateway.routing.AgentServerClient;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Heartbeat service that periodically pings the AgentServer to keep the agent session warm.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.heartbeat.heartbeat.GatewayHeartbeatService}.
 * Python uses {@code asyncio.create_task(self._run_loop())} for the loop; Java uses a
 * {@link ScheduledExecutorService} on a named daemon thread.
 *
 * <p>Each {@code _tick()} builds an E2A envelope via {@link GatewayNormalize#e2aFromAgentFields}, sends it as a unary
 * request via {@link AgentServerClient#sendRequest(E2AEnvelope)}, checks whether the response contains the
 * {@code HEARTBEAT_OK} sentinel, and optionally relays the response to another channel.
 *
 * @since 0.2.0
 */
public class GatewayHeartbeatService implements IHeartbeat {

    private static final Logger LOG = LoggerFactory.getLogger(GatewayHeartbeatService.class);
    private static final SecureRandom RNG = new SecureRandom();

    private final AgentServerClient agentClient;
    private final HeartbeatConfig config;
    private final MessageHandler messageHandler;
    private volatile boolean running = false;
    private ScheduledFuture<?> scheduledFuture;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            Threads.daemonFactory("heartbeat-loop-"));
    private volatile Boolean lastTickOk = null;
    private volatile Double lastTickAt = null;

    /**
     * @param agentClient agent server client
     * @param config heartbeat config
     * @param messageHandler message handler (nullable — disables relay)
     * @since 0.2.0
     */
    public GatewayHeartbeatService(AgentServerClient agentClient, HeartbeatConfig config,
            MessageHandler messageHandler) {
        this.agentClient = agentClient;
        this.config = config;
        this.messageHandler = messageHandler;
    }

    @Override
    public CompletableFuture<Void> start() {
        running = true;
        long intervalMs = (long) (config.getIntervalSeconds() * 1000);
        scheduledFuture = scheduler.scheduleAtFixedRate(this::tick, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        LOG.info("heartbeat started: interval={}s", config.getIntervalSeconds());
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> stop() {
        running = false;
        if (scheduledFuture != null) {
            scheduledFuture.cancel(false);
            scheduledFuture = null;
        }
        LOG.info("heartbeat stopped");
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /**
     * Single heartbeat tick (mirrors Python {@code async def _tick}).
     *
     * <p>Sends a unary request with the {@code HEARTBEAT_PROMPT} prompt and checks the response for the
     * {@code HEARTBEAT_OK} sentinel. Optionally relays the response to another channel.
     *
     * @since 0.2.0
     */
    void tick() {
        if (!isActiveNow()) {
            LOG.debug("skipping heartbeat tick — outside active hours");
            return;
        }
        String ts = Long.toHexString(System.currentTimeMillis());
        byte[] rand = new byte[3];
        RNG.nextBytes(rand);
        String suffix = HexFormat.of().formatHex(rand);
        String requestId = "heartbeat-" + ts + "_" + suffix;
        String sessionId = "heartbeat_" + ts + "_" + suffix;
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("heartbeat", HeartbeatConfig.HEARTBEAT_PROMPT);
        params.put("run", Map.of("kind", "heartbeat",
                "context", Map.of("reason", "interval", "session_id", sessionId)));
        E2AEnvelope envelope = GatewayNormalize.e2aFromAgentFields(requestId, config.getChannelId(), sessionId,
                null, params, false, System.currentTimeMillis() / 1000.0, null);
        try {
            AgentResponse resp;
            Double timeout = config.getTimeoutSeconds();
            if (timeout != null && timeout > 0) {
                resp = agentClient.sendRequest(envelope).get((long) (timeout * 1000), TimeUnit.MILLISECONDS);
            } else {
                resp = agentClient.sendRequest(envelope).get();
            }
            lastTickAt = (double) System.currentTimeMillis() / 1000.0;
            lastTickOk = true;
            Map<String, Object> payload = resp.getPayload() instanceof Map ? resp.getPayload() : Map.of();
            String heartbeatContent = extractHeartbeatContent(payload);
            if (heartbeatContent != null && heartbeatContent.toUpperCase().contains(HeartbeatConfig.HEARTBEAT_OK)) {
                LOG.debug("heartbeat ok: request_id={}", requestId);
            } else {
                LOG.info("heartbeat non-OK response: request_id={} content={}", requestId,
                        heartbeatContent != null && heartbeatContent.length() > 200
                                ? heartbeatContent.substring(0, 200) : heartbeatContent);
            }
            maybeRelay(heartbeatContent, requestId, sessionId);
        } catch (java.util.concurrent.TimeoutException e) {
            lastTickAt = (double) System.currentTimeMillis() / 1000.0;
            lastTickOk = false;
            LOG.warn("heartbeat timeout: request_id={} timeout={}s", requestId, config.getTimeoutSeconds());
        } catch (Exception e) {
            lastTickAt = (double) System.currentTimeMillis() / 1000.0;
            lastTickOk = false;
            LOG.warn("heartbeat failed: request_id={} err={}", requestId, e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private static String extractHeartbeatContent(Map<String, Object> payload) {
        Object hb = payload.get("heartbeat");
        if (hb instanceof String s) {
            return s;
        }
        Object content = payload.get("content");
        if (content instanceof Map<?, ?> cm) {
            Object out = cm.get("output");
            if (out instanceof String s) {
                return s;
            }
        }
        if (content instanceof String s) {
            return s;
        }
        return null;
    }

    private void maybeRelay(String heartbeatContent, String requestId, String sessionId) {
        String relayChannelId = config.getRelayChannelId();
        if (relayChannelId == null || relayChannelId.isEmpty() || messageHandler == null) {
            return;
        }
        Message relayMsg = new Message("heartbeat-relay-" + requestId, "event", relayChannelId, sessionId,
                Map.of(), System.currentTimeMillis() / 1000.0, true);
        relayMsg.setPayload(Map.of("heartbeat", heartbeatContent != null ? heartbeatContent : ""));
        relayMsg.setEventType(EventType.HEARTBEAT_RELAY);
        messageHandler.publishRobotMessages(relayMsg);
    }

    /**
     * @return whether the last tick succeeded ({@code null} if no tick has run yet)
     * @since 0.2.0
     */
    public Boolean getLastTickOk() {
        return lastTickOk;
    }

    /**
     * @return epoch-seconds timestamp of the last tick ({@code null} if no tick has run yet)
     * @since 0.2.0
     */
    public Double getLastTickAt() {
        return lastTickAt;
    }

    /**
     * Check whether the current local time is within the configured active-hours window.
     *
     * <p>Mirrors Python {@code def _is_active_now}. Returns {@code true} if no window is configured. Supports
     * cross-midnight windows where {@code start > end}.
     *
     * @since 0.2.0
     */
    boolean isActiveNow() {
        Map<String, String> ah = normalizeActiveHours(config.getActiveHours());
        if (ah == null || ah.isEmpty()) {
            return true;
        }
        try {
            int startMin = parseHm(ah.getOrDefault("start", "00:00"));
            int endMin = parseHm(ah.getOrDefault("end", "23:59"));
            java.time.LocalTime now = java.time.LocalTime.now();
            int nowMin = now.getHour() * 60 + now.getMinute();
            if (startMin <= endMin) {
                return startMin <= nowMin && nowMin < endMin;
            }
            // cross-midnight
            return nowMin >= startMin || nowMin < endMin;
        } catch (Exception e) {
            LOG.warn("failed to evaluate active_hours={}, defaulting to active: {}", ah, e.getMessage());
            return true;
        }
    }

    private static int parseHm(String s) {
        if (s == null || s.isBlank()) {
            return 0;
        }
        String[] parts = s.split(":");
        int h = Integer.parseInt(parts[0].trim());
        int m = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : 0;
        return h * 60 + m;
    }

    /**
     * Normalize active-hours map (converts int minute-counts to {@code "HH:MM"} strings).
     *
     * <p>Mirrors Python's module-level {@code normalize_active_hours(active_hours)} function. Returns the input
     * unchanged if null or not a map. For keys {@code "start"}/{@code "end"} with int/float values, converts minutes
     * to {@code "HH:MM"}; string values kept as-is.
     *
     * @param activeHours raw active-hours map (nullable)
     * @return normalized map, or {@code null} if input was null/empty
     * @since 0.2.0
     */
    @SuppressWarnings("unchecked")
    public static Map<String, String> normalizeActiveHours(Map<String, String> activeHours) {
        if (activeHours == null || activeHours.isEmpty()) {
            return activeHours;
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : activeHours.entrySet()) {
            String key = e.getKey();
            Object v = e.getValue();
            if (v == null) {
                out.put(key, "");
                continue;
            }
            if (v instanceof Number n) {
                int minutes = n.intValue();
                int h = minutes / 60;
                int m = minutes % 60;
                out.put(key, String.format("%02d:%02d", h, m));
            } else {
                out.put(key, String.valueOf(v));
            }
        }
        return out;
    }

    /**
     * @return a summary of the current heartbeat config
     * @since 0.2.0
     */
    public Map<String, Object> getHeartbeatConf() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("every", config.getIntervalSeconds());
        out.put("target", config.getRelayChannelId());
        out.put("active_hours", normalizeActiveHours(config.getActiveHours()));
        return out;
    }

    /**
     * Update the heartbeat config (mirrors Python {@code async def set_heartbeat_conf}).
     *
     * @param every new interval (nullable skips update)
     * @param target new relay channel (nullable skips update)
     * @param activeHours new active-hours (nullable skips update)
     * @since 0.2.0
     */
    public void setHeartbeatConf(Double every, String target, Map<String, String> activeHours) {
        if (every != null) {
            if (every <= 0) {
                throw new IllegalArgumentException("heartbeat 'every' must be > 0");
            }
            config.setIntervalSeconds(every);
        }
        if (target != null) {
            config.setRelayChannelId(target);
        }
        if (activeHours != null) {
            config.setActiveHours(activeHours);
        }
        boolean wasRunning = running;
        if (wasRunning) {
            stop();
        }
        lastTickOk = null;
        lastTickAt = null;
        if (wasRunning) {
            start();
        }
    }
}

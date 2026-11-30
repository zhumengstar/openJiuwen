/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.recommendation;

import com.openjiuwen.swarm.common.Config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Proactive engine — service that scans user conversations, updates the user
 * profile, and decides whether to proactively reach out with a skill
 * recommendation, task reminder, or need exploration message.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.recommendation.proactive_engine}.
 *
 * <p>This is a pure service class that responds to external calls (from
 * CronScheduler or manual triggers). It does NOT run its own background tick
 * loop.
 *
 * <p>Runs in AgentServer process. Decision is made by a proactive lightweight
 * agent ({@link #setProactiveAgent}); the recommendation message is generated
 * by the main agent — tick triggers it via
 * {@link #setTriggerMainAgentCallback}, so the message naturally enters the
 * main agent's context engine and streams to the frontend.
 */
public final class ProactiveEngine {

    private static final Logger LOG = LoggerFactory.getLogger(ProactiveEngine.class);

    // proactive 数值配置项的合法区间
    static final int PROACTIVE_INT_LO = 1;
    static final int PROACTIVE_INT_HI = 50;
    private static final Pattern INT_PATTERN = Pattern.compile("[0-9]+");

    private int maxPerDay;
    private int maxRounds;
    private boolean enabled;
    private double lastTickAt = 0.0;

    private Object proactiveAgent;
    private Object triggerMainAgentCallback;
    private Object checkAgentAvailableCallback;
    private Object sendNotificationCallback;

    /**
     * @param config proactive_recommendation config section
     */
    public ProactiveEngine(Map<String, Object> config) {
        if (config == null) {
            config = java.util.Collections.emptyMap();
        }
        this.maxPerDay = safeProactiveInt(config.get("max_recommend_per_day"), 5);
        this.maxRounds = safeProactiveInt(config.get("max_rounds_per_tick"), 20);
        this.enabled = toBool(config.get("enabled"), false);
        this.lastTickAt = 0.0;
    }

    public ProactiveEngine() {
        this(null);
    }

    /**
     * Read proactive int config defensively.
     */
    static int safeProactiveInt(Object val, int def) {
        String raw = val != null ? String.valueOf(val).strip() : "";
        if (raw.isEmpty() || !INT_PATTERN.matcher(raw).matches()) {
            LOG.warn("[ProactiveEngine] invalid int config {}, fallback to default {}",
                    val, def);
            return def;
        }
        int n = Integer.parseInt(raw);
        if (n < PROACTIVE_INT_LO || n > PROACTIVE_INT_HI) {
            LOG.warn("[ProactiveEngine] int config {} out of [{},{}], fallback to default {}",
                    val, PROACTIVE_INT_LO, PROACTIVE_INT_HI, def);
            return def;
        }
        return n;
    }

    private static boolean toBool(Object v, boolean def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(String.valueOf(v));
    }

    // ── Injectables ─────────────────────────────────────────────

    /**
     * Set the proactive lightweight agent used for recommendation decision.
     *
     * @param agent a DeepAgent instance (no tools, no task_loop, single-round)
     */
    public void setProactiveAgent(Object agent) {
        this.proactiveAgent = agent;
    }

    public double getLastTickAt() {
        return lastTickAt;
    }

    /**
     * Rebuild the proactive agent (e.g. after model config changed).
     */
    public void rebuildProactiveAgent(java.util.function.Supplier<Object> builder) {
        try {
            Object newAgent = builder.get();
            if (newAgent != null) {
                this.proactiveAgent = newAgent;
                LOG.info("[ProactiveEngine] proactive agent rebuilt (model config refreshed)");
            }
        } catch (Exception e) {
            LOG.warn("[ProactiveEngine] proactive agent rebuild failed: {}", e.getMessage());
        }
    }

    public void setTriggerMainAgentCallback(Object callback) {
        this.triggerMainAgentCallback = callback;
    }

    public void setCheckAgentAvailableCallback(Object callback) {
        this.checkAgentAvailableCallback = callback;
    }

    public void setSendNotificationCallback(Object callback) {
        this.sendNotificationCallback = callback;
    }

    /**
     * Hot-reload configuration without restarting the process.
     */
    public void reloadConfig(Map<String, Object> config) {
        if (config == null) {
            return;
        }
        boolean newEnabled = toBool(config.get("enabled"), false);
        int newMaxPerDay = safeProactiveInt(config.get("max_recommend_per_day"), this.maxPerDay);
        int newMaxRounds = safeProactiveInt(config.get("max_rounds_per_tick"), this.maxRounds);

        this.maxPerDay = newMaxPerDay;
        this.maxRounds = newMaxRounds;
        this.enabled = newEnabled;
        LOG.info("[ProactiveEngine] config reloaded (enabled={}, max_per_day={})",
                newEnabled, newMaxPerDay);
    }

    // ── Tick ─────────────────────────────────────────────────────

    /**
     * Trigger a recommendation tick.
     *
     * @param targetChannel optional channel ID to deliver the recommendation to;
     *                       if {@code null}, uses the most recently active session
     * @return {@code true} if a recommendation was made
     */
    public boolean tickNow(String targetChannel) {
        if (!enabled) {
            LOG.debug("[ProactiveEngine] engine disabled, skipping tick");
            return false;
        }
        LOG.info("[ProactiveEngine] tick_now called (target_channel={})", targetChannel);
        try {
            return tick(targetChannel);
        } catch (Exception e) {
            LOG.warn("[ProactiveEngine] tick_now failed: {}", e.getMessage(), e);
            return false;
        }
    }

    public boolean tickNow() {
        return tickNow(null);
    }

    private boolean tick(String targetChannel) {
        // Maintenance: prune stale data
        try {
            runMaintenance();
        } catch (Exception e) {
            LOG.debug("[ProactiveEngine] maintenance failed: {}", e.getMessage());
        }

        // Step 0: check agent availability
        if (checkAgentAvailableCallback != null) {
            try {
                if (!invokeCheckAgentAvailable(targetChannel)) {
                    LOG.debug("[ProactiveEngine] no active agent for channel={}, skipping tick",
                            targetChannel);
                    lastTickAt = System.currentTimeMillis() / 1000.0;
                    return false;
                }
            } catch (Exception e) {
                LOG.debug("[ProactiveEngine] check_agent_available failed: {}", e.getMessage());
            }
        }

        // Gate: daily budget
        if (ProactiveActions.todayRecommendCount() >= maxPerDay) {
            LOG.info("[ProactiveEngine] daily limit reached ({}/{}), skipping tick",
                    ProactiveActions.todayRecommendCount(), maxPerDay);
            if (sendNotificationCallback != null) {
                try {
                    invokeSendNotification(targetChannel,
                            "今日主动推荐已达每日上限（" + maxPerDay + " 条），明日恢复。");
                } catch (Exception e) {
                    LOG.debug("[ProactiveEngine] send_notification failed: {}", e.getMessage());
                }
            }
            lastTickAt = System.currentTimeMillis() / 1000.0;
            return false;
        }

        // Step 1: Build situation report
        Object[] skillsResult = ProactiveActions.getAllSkills();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> availableSkills = (List<Map<String, Object>>) skillsResult[1];

        SituationReport.Report report = SituationReport.buildSituationReport(
                maxRounds, availableSkills, "agent");

        if (report.isEmpty()) {
            LOG.debug("[ProactiveEngine] situation report empty, skipping tick");
            lastTickAt = System.currentTimeMillis() / 1000.0;
            return false;
        }
        String reportText = report.renderForLlm();

        // Step 2: LLM analysis + decision
        ProfileExtractor.RecommendationState state = ProfileExtractor.loadRecommendationState();
        if (proactiveAgent == null) {
            LOG.debug("[ProactiveEngine] no proactive agent available, skipping tick");
            lastTickAt = System.currentTimeMillis() / 1000.0;
            return false;
        }

        ProactiveActions.AnalysisResult result = ProactiveActions.analyzeAndDecide(
                reportText, state, availableSkills, proactiveAgent);

        // Step 3: Check if we have a recommendation
        ProactiveActions.RecommendationDecision decision = result.getDecision();
        if (decision == null) {
            LOG.debug("[ProactiveEngine] no recommendation this tick");
            lastTickAt = System.currentTimeMillis() / 1000.0;
            return false;
        }

        // Step 4: Cooldown check
        if (!ProactiveActions.isCooledDown(decision.getTarget(), state)) {
            LOG.debug("[ProactiveEngine] '{}' still in cooldown, skipping", decision.getTarget());
            lastTickAt = System.currentTimeMillis() / 1000.0;
            return false;
        }

        // Step 5: Pick delivery target
        SituationReport.SessionSummary targetSession;
        if (targetChannel != null && !targetChannel.isEmpty()) {
            targetSession = report.findSessionForChannel(targetChannel);
            if (targetSession == null) {
                LOG.debug("[ProactiveEngine] no session found for channel '{}'", targetChannel);
                lastTickAt = System.currentTimeMillis() / 1000.0;
                return false;
            }
        } else {
            targetSession = report.mostRecentActiveSession();
            if (targetSession == null) {
                LOG.debug("[ProactiveEngine] no active session for delivery");
                lastTickAt = System.currentTimeMillis() / 1000.0;
                return false;
            }
        }

        // Step 6: Trigger main agent to generate & deliver
        if (triggerMainAgentCallback == null) {
            LOG.warn("[ProactiveEngine] no trigger_main_agent_callback, skipping");
            lastTickAt = System.currentTimeMillis() / 1000.0;
            return false;
        }

        final SituationReport.SessionSummary finalTargetSession = targetSession;
        final ProactiveActions.RecommendationDecision finalDecision = decision;
        final ProfileExtractor.RecommendationState finalState = state;
        Runnable onDelivered = () -> {
            ProactiveActions.incrementDailyCount();
            ProactiveActions.markRecommended(finalDecision.getTarget(), finalState);
            Map<String, Object> rec = new java.util.LinkedHashMap<>();
            rec.put("type", finalDecision.getType());
            rec.put("target", finalDecision.getTarget());
            rec.put("reason", finalDecision.getReason());
            rec.put("urgency", finalDecision.getUrgency());
            rec.put("tick_at", System.currentTimeMillis() / 1000.0);
            rec.put("session_id", finalTargetSession.getSessionId());
            finalState.addRecommendation(rec);
            finalState.touch();
            ProfileExtractor.saveRecommendationState(finalState);
            String sid = finalTargetSession.getSessionId();
            String sidShort = sid.length() >= 20 ? sid.substring(0, 20) : sid;
            LOG.info("[ProactiveEngine] delivered '{}' (type={}, urgency={}, session={})",
                    finalDecision.getTarget(), finalDecision.getType(),
                    String.format("%.2f", finalDecision.getUrgency()), sidShort);
        };

        boolean triggered = ProactiveActions.triggerMainAgent(
                targetSession.getSessionId(), targetChannel,
                decision, triggerMainAgentCallback, onDelivered);
        if (!triggered) {
            LOG.info("[ProactiveEngine] not triggered (session busy, duplicate inflight, " +
                    "or trigger failed), skipping");
            lastTickAt = System.currentTimeMillis() / 1000.0;
            return false;
        }

        lastTickAt = System.currentTimeMillis() / 1000.0;
        return true;
    }

    // ── Maintenance helpers ──────────────────────────────────────

    /**
     * Prune stale data from daily counts and cooldown records.
     */
    public static void runMaintenance() {
        ProactiveActions.pruneDailyCounts();
        ProfileExtractor.RecommendationState state = ProfileExtractor.loadRecommendationState();
        ProactiveActions.pruneCooldownRecords(state);
        ProfileExtractor.saveRecommendationState(state);
        LOG.debug("[ProactiveEngine] maintenance completed");
    }

    // ── Callback invocation helpers (stubs until SPI is wired) ────

    @SuppressWarnings("unchecked")
    private boolean invokeCheckAgentAvailable(String targetChannel) throws Exception {
        // TODO: Wire to check_agent_available_callback via functional interface
        LOG.debug("[ProactiveEngine] check_agent_available stubbed for channel={}", targetChannel);
        return true; // optimistic default: assume agent available
    }

    private void invokeSendNotification(String targetChannel, String message) throws Exception {
        // TODO: Wire to send_notification_callback via functional interface
        LOG.debug("[ProactiveEngine] send_notification stubbed: channel={}, msg={}",
                targetChannel, message);
    }
}

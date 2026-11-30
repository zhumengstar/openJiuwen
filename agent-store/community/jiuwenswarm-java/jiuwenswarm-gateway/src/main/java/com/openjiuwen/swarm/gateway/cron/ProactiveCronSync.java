/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.cron;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Auto-register the proactive-recommendation tick cron job.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.gateway.cron.proactive_cron_sync}.
 *
 * <p>{@code ProactiveEngine} does not run its own loop — it relies on an external caller to invoke
 * {@code tick_now()}. The scheduler handles a job with {@code mode == "proactive.tick"} (sends a
 * {@code PROACTIVE_TICK} WS request to the AgentServer), but nothing was creating such a job.
 * This module reconciles the cron store with the {@code proactive_recommendation} config:
 *
 * <ul>
 *   <li>{@code enabled == true}  → ensure the job exists (created if missing with default schedule;
 *       left untouched if already present, so schedule edits in the Cron panel are preserved).</li>
 *   <li>{@code enabled == false} → delete the job if it exists.</li>
 * </ul>
 *
 * <p>The schedule (cron expression / offset / timezone / target channel) is owned by the Cron panel
 * once the job exists — this module only seeds the initial defaults on first creation.
 *
 * <p>Called from: (1) Gateway startup after the cron scheduler starts;
 * (2) config-saved hook when the proactive {@code enabled} key changes.
 *
 * <p>Idempotent: uses a fixed job id ({@link #PROACTIVE_JOB_ID}) so repeated calls never duplicate.
 *
 * @since 0.2.5
 */
public final class ProactiveCronSync {

    private static final Logger LOG = LoggerFactory.getLogger(ProactiveCronSync.class);

    public static final String PROACTIVE_JOB_ID = "proactive-tick-auto";
    public static final String PROACTIVE_JOB_NAME = "主动推荐定时检查";
    /** Default schedule on first creation: every hour at second 20, minute 0. */
    public static final String DEFAULT_CRON_EXPR = "20 0 * * * * *";
    /** Default push target channel; user can edit in cron panel. */
    public static final String DEFAULT_TARGET_CHANNEL = "web";

    private ProactiveCronSync() {
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> getProactiveCfg(Map<String, Object> configPayload) {
        if (configPayload == null) {
            return Map.of();
        }
        Object cfg = configPayload.get("proactive_recommendation");
        return cfg instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    /**
     * Sync the proactive.tick job with the config (create/delete). Idempotent.
     *
     * <p>Only looks at {@code enabled}: on → ensure job exists (create only if missing);
     * off → delete. The cron expression is not config-driven after initial creation.
     *
     * @param cronController cron controller (nullable)
     * @param configPayload  config payload (nullable)
     * @return a future that completes when the sync is done
     * @since 0.2.5
     */
    public static CompletableFuture<Void> syncProactiveTickJob(
            CronController cronController, Map<String, Object> configPayload) {
        if (cronController == null) {
            LOG.debug("[ProactiveAutoReg] cron_controller is null, skip");
            return CompletableFuture.completedFuture(null);
        }
        try {
            Map<String, Object> cfg = getProactiveCfg(configPayload);
            boolean enabled = Boolean.TRUE.equals(cfg.get("enabled"));
            if (!enabled) {
                return ensureDeleted(cronController);
            }
            return ensurePresent(cronController);
        } catch (Exception exc) {
            LOG.warn("[ProactiveAutoReg] sync failed (non-fatal): {}", exc.getMessage(), exc);
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Ensure the proactive.tick job exists. Create with defaults if missing; leave untouched if
     * present to preserve panel-edited schedule.
     */
    private static CompletableFuture<Void> ensurePresent(CronController cronController) {
        return findJob(cronController).thenCompose(existing -> {
            if (existing == null) {
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("id", PROACTIVE_JOB_ID);
                params.put("name", PROACTIVE_JOB_NAME);
                params.put("cron_expr", DEFAULT_CRON_EXPR);
                params.put("timezone", "Asia/Shanghai");
                params.put("enabled", true);
                params.put("description", "由主动推荐开关自动创建/删除；调度表达式可在定时任务面板编辑");
                params.put("targets", DEFAULT_TARGET_CHANNEL);
                params.put("mode", "proactive.tick");
                params.put("wake_offset_seconds", 0);
                return cronController.createJob(params)
                        .thenRun(() -> LOG.info("[ProactiveAutoReg] created proactive.tick job (cron={})",
                                DEFAULT_CRON_EXPR));
            }
            Object cronExpr = existing.get("cron_expr");
            LOG.debug("[ProactiveAutoReg] job already exists, leaving schedule untouched (cron={})",
                    cronExpr != null ? cronExpr.toString().strip() : "");
            return CompletableFuture.completedFuture(null);
        });
    }

    /**
     * Delete the proactive.tick job if it exists. Uses force=true to bypass the store's
     * manual-delete protection (this is the config-switch-off path, which is legitimate).
     */
    private static CompletableFuture<Void> ensureDeleted(CronController cronController) {
        return findJob(cronController).thenCompose(existing -> {
            if (existing == null) {
                return CompletableFuture.completedFuture(null);
            }
            return cronController.deleteJob(PROACTIVE_JOB_ID, true)
                    .thenRun(() -> LOG.info("[ProactiveAutoReg] deleted proactive.tick job (disabled in config)"));
        });
    }

    /**
     * Return the auto-managed proactive job dict if it exists in the store.
     */
    private static CompletableFuture<Map<String, Object>> findJob(CronController cronController) {
        return cronController.getJob(PROACTIVE_JOB_ID)
                .exceptionally(ex -> {
                    LOG.debug("[ProactiveAutoReg] get_job failed: {}", ex.getMessage());
                    return null;
                })
                .thenCompose(job -> {
                    if (job != null) {
                        return CompletableFuture.completedFuture(job);
                    }
                    // Fall back to listing all jobs
                    return cronController.listJobs()
                            .exceptionally(ex -> {
                                LOG.debug("[ProactiveAutoReg] list_jobs fallback failed: {}", ex.getMessage());
                                return java.util.List.of();
                            })
                            .thenApply(jobs -> {
                                for (Map<String, Object> j : jobs) {
                                    if (PROACTIVE_JOB_ID.equals(j.get("id"))) {
                                        return j;
                                    }
                                }
                                return null;
                            });
                });
    }
}

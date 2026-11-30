/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.cron;

import com.openjiuwen.swarm.common.SwarmException;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.common.e2a.GatewayNormalize;
import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * High-level cron API used by WebChannel handlers and the Agent tool interface.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.cron.controller.CronController}. Singleton via
 * {@link #getInstance(CronJobStore, CronSchedulerService)} / {@link #resetInstance()}.
 *
 * <p>Exposes 8 RPC methods that delegate to {@link CronJobStore} (persistence) and {@link CronSchedulerService}
 * (scheduling), calling {@link CronSchedulerService#reload()} after each mutation.
 *
 * <p>{@link #getTools()} returns an empty list until a tool adapter is registered.
 *
 * @since 0.2.0
 */
public class CronController {

    private static final Logger LOG = LoggerFactory.getLogger(CronController.class);

    private static volatile CronController instance;

    private final CronJobStore store;
    private final CronSchedulerService scheduler;
    private volatile CronTargetChannel targetChannel;

    private static final List<String> DESCRIPTION_TIME_KEYWORDS = List.of(
            "每天", "每周", "每月", "上午", "下午", "早上", "晚上", "凌晨");

    /**
     * Construct (or return) the singleton.
     *
     * <p>Mirrors Python {@code __init__}. Keyword-only in Python; positional in Java.
     *
     * @param store cron job store
     * @param scheduler cron scheduler service
     * @since 0.2.0
     */
    public CronController(CronJobStore store, CronSchedulerService scheduler) {
        CronController existing = instance;
        if (existing != null) {
            this.store = existing.store;
            this.scheduler = existing.scheduler;
            this.targetChannel = existing.targetChannel;
            return;
        }
        synchronized (CronController.class) {
            if (instance != null) {
                CronController cur = instance;
                this.store = cur.store;
                this.scheduler = cur.scheduler;
                this.targetChannel = cur.targetChannel;
                return;
            }
            this.store = java.util.Objects.requireNonNull(store, "store");
            this.scheduler = java.util.Objects.requireNonNull(scheduler, "scheduler");
            instance = this;
        }
    }

    /**
     * Get the singleton instance.
     *
     * <p>Mirrors Python {@code @classmethod get_instance(cls, *, store=None, scheduler=None)}.
     *
     * @param store cron job store (nullable if already initialized)
     * @param scheduler cron scheduler (nullable if already initialized)
     * @return the singleton
     * @throws IllegalStateException if not yet created and both store and scheduler are null
     * @since 0.2.0
     */
    public static CronController getInstance(CronJobStore store, CronSchedulerService scheduler) {
        CronController existing = instance;
        if (existing != null) {
            return existing;
        }
        if (store == null && scheduler == null) {
            throw new IllegalStateException(
                    "CronController not initialized. Call getInstance(store=..., scheduler=...) first.");
        }
        return new CronController(store, scheduler);
    }

    /**
     * Reset the singleton (testing only).
     *
     * <p>Mirrors Python {@code @classmethod reset_instance(cls)}.
     *
     * @since 0.2.0
     */
    public static void resetInstance() {
        instance = null;
    }

    /**
     * Set the default target channel.
     *
     * <p>Mirrors Python {@code set_target_channel}.
     *
     * @param channel target channel
     * @since 0.2.0
     */
    public void setTargetChannel(CronTargetChannel channel) {
        this.targetChannel = channel;
    }

    // Helpers
    /**
     * Validate a cron schedule.
     *
     * <p>Mirrors Python {@code _validate_schedule}.
     */
    private static void validateSchedule(String cronExpr, String timezone) {
        ZoneId tz = ZoneId.of(timezone);
        ZonedDateTime base = ZonedDateTime.now(tz);
        CronExpr.validateCronExpression(cronExpr, timezone);
    }

    /**
     * Normalize the targets string.
     *
     * <p>Mirrors Python {@code _normalize_targets}.
     */
    private String normalizeTargets(Object raw) {
        if (targetChannel == null && (raw == null || strOr(raw, "").isEmpty())) {
            throw new IllegalArgumentException("targets is required when target_channel is not set");
        }
        if (raw == null || strOr(raw, "").isEmpty()) {
            return CronJob.normalizeTargetChannelIdOrDefault(targetChannel.value());
        }
        String rawStr = strOr(raw, "").strip();
        if (!CronJob.isValidTargetChannelId(rawStr)) {
            throw new IllegalArgumentException(
                    "targets must be one of web/feishu/whatsapp/wecom/xiaoyi or feishu_enterprise:<app_id>");
        }
        return CronJob.normalizeTargetChannelIdOrDefault(rawStr);
    }

    /**
     * Normalize the description (strip time keywords if name present).
     *
     * <p>Mirrors Python {@code _normalize_description}.
     */
    private static String normalizeDescription(String description, String name) {
        if (name == null || name.isEmpty()) {
            return description;
        }
        boolean hasTimeKeyword = false;
        for (String kw : DESCRIPTION_TIME_KEYWORDS) {
            if (description.contains(kw)) {
                hasTimeKeyword = true;
                break;
            }
        }
        if (!hasTimeKeyword) {
            return description;
        }
        if (description.contains(name) || description.endsWith(name)) {
            return name;
        }
        return description;
    }

    /**
     * Resolve the routing session id for feishu enterprise targets.
     *
     * <p>Mirrors Python {@code _routing_session_id_for_enterprise}.
     */
    private static String routingSessionIdForEnterprise(String targets, Object raw) {
        if (!targets.startsWith("feishu_enterprise:")) {
            return null;
        }
        if (!(raw instanceof String s) || s.isEmpty() || !s.contains("::")) {
            return null;
        }
        String[] parts = s.split("::");
        if (parts.length < 3 || !"feishu".equals(parts[0])) {
            return null;
        }
        return s;
    }

    // RPC methods
    /**
     * List all cron jobs.
     *
     * <p>Mirrors Python {@code list_jobs}.
     *
     * @return future of a list of job dicts
     * @since 0.2.0
     */
    public CompletableFuture<List<Map<String, Object>>> listJobs() {
        return store.listJobs().thenApply(jobs -> {
            List<Map<String, Object>> out = new ArrayList<>();
            for (CronJob j : jobs) {
                out.add(j.toDict());
            }
            return out;
        });
    }

    /**
     * Get a single cron job by id.
     *
     * <p>Mirrors Python {@code get_job}.
     *
     * @param jobId job id
     * @return future of the job dict, or null if not found
     * @since 0.2.0
     */
    public CompletableFuture<Map<String, Object>> getJob(String jobId) {
        return store.getJob(jobId).thenApply(job -> job != null ? job.toDict() : null);
    }

    /**
     * Create a cron job.
     *
     * <p>Mirrors Python {@code create_job}.
     *
     * @param params job parameters
     * @return future of the created job dict
     * @since 0.2.0
     */
    @SuppressWarnings("unchecked")
    public CompletableFuture<Map<String, Object>> createJob(Map<String, Object> params) {
        String name = strOr(params.get("name"), "");
        String cronExpr = strOr(params.get("cron_expr"), "");
        String timezone = strOr(params.get("timezone"), "Asia/Shanghai");
        boolean enabled = boolOr(params.get("enabled"), true);
        String description = strOr(params.get("description"), "");
        Integer wakeOffsetSeconds = params.get("wake_offset_seconds") instanceof Number n
                ? n.intValue() : null;
        Object rawTargets = params.get("targets");
        String mode = strOr(params.get("mode"), "agent");
        String targets = normalizeTargets(rawTargets);
        validateSchedule(cronExpr, timezone);
        description = normalizeDescription(description, name);
        String routingSid = routingSessionIdForEnterprise(targets, params.get("session_id"));
        String chatType = strOr(params.get("chat_type"), null);
        Boolean deleteAfterRun = params.get("delete_after_run") instanceof Boolean b ? b : null;

        CronJobStore.CreateJobParams.Builder builder = CronJobStore.CreateJobParams.builder()
                .name(name)
                .cronExpr(cronExpr)
                .timezone(timezone)
                .enabled(enabled)
                .description(description)
                .targets(targets)
                .mode(mode)
                .chatType(chatType)
                .deleteAfterRun(deleteAfterRun);
        if (wakeOffsetSeconds != null) {
            builder.wakeOffsetSeconds(wakeOffsetSeconds);
        }
        if (routingSid != null) {
            builder.sessionId(routingSid);
        }
        return store.createJob(builder.build())
                .thenCompose(job -> scheduler.reload().thenApply(v -> job.toDict()));
    }

    /**
     * Update a cron job.
     *
     * <p>Mirrors Python {@code update_job}.
     *
     * @param jobId job id
     * @param patch patch map
     * @return future of the updated job dict
     * @since 0.2.0
     */
    @SuppressWarnings("unchecked")
    public CompletableFuture<Map<String, Object>> updateJob(String jobId, Map<String, Object> patch) {
        Map<String, Object> patchCopy = new LinkedHashMap<>(patch);
        return store.getJob(jobId).thenCompose(existing -> {
            if (existing == null) {
                CompletableFuture<Map<String, Object>> err = new CompletableFuture<>();
                err.completeExceptionally(new IllegalArgumentException("job not found: " + jobId));
                return err;
            }
            if (patchCopy.containsKey("targets")) {
                patchCopy.put("targets", normalizeTargets(patchCopy.get("targets")));
            }
            if (patchCopy.containsKey("cron_expr") || patchCopy.containsKey("timezone")) {
                String cronExpr = patchCopy.containsKey("cron_expr")
                        ? strOr(patchCopy.get("cron_expr"), "") : existing.getCronExpr();
                String timezone = patchCopy.containsKey("timezone")
                        ? strOr(patchCopy.get("timezone"), "") : existing.getTimezone();
                validateSchedule(cronExpr, timezone);
            }
            if (patchCopy.containsKey("description")) {
                String name = patchCopy.containsKey("name")
                        ? strOr(patchCopy.get("name"), "") : existing.getName();
                patchCopy.put("description",
                        normalizeDescription(strOr(patchCopy.get("description"), ""), name));
            }
            String finalTargets = strOr(patchCopy.get("targets"), existing.getTargets());
            if (patchCopy.containsKey("session_id")) {
                String rsid = routingSessionIdForEnterprise(finalTargets, patchCopy.get("session_id"));
                if (rsid != null) {
                    patchCopy.put("session_id", rsid);
                } else {
                    patchCopy.put("session_id", null);
                }
            } else if (patchCopy.containsKey("targets") && !finalTargets.startsWith("feishu_enterprise:")) {
                patchCopy.put("session_id", null);
            }
            return store.updateJob(jobId, patchCopy)
                    .thenCompose(job -> scheduler.reload().thenApply(v -> job.toDict()));
        });
    }

    /**
     * Delete a cron job.
     *
     * <p>Mirrors Python {@code delete_job}.
     *
     * @param jobId job id
     * @return future of whether the job was deleted
     * @since 0.2.0
     */
    public CompletableFuture<Boolean> deleteJob(String jobId) {
        return deleteJob(jobId, false);
    }

    /**
     * Delete a cron job.
     *
     * <p>Mirrors Python {@code delete_job} with {@code force} parameter.
     * The {@code force} flag bypasses the proactive.tick manual-delete protection.
     *
     * @param jobId job id
     * @param force bypass proactive.tick protection (internal use only)
     * @return future of whether the job was deleted
     * @since 0.2.5
     */
    public CompletableFuture<Boolean> deleteJob(String jobId, boolean force) {
        return store.deleteJob(jobId, force).thenCompose(deleted -> {
            if (deleted) {
                return scheduler.reload().thenApply(v -> deleted);
            }
            return CompletableFuture.completedFuture(deleted);
        });
    }

    /**
     * Toggle a cron job's enabled state.
     *
     * <p>Mirrors Python {@code toggle_job}.
     *
     * @param jobId job id
     * @param enabled enabled state
     * @return future of the updated job dict
     * @since 0.2.0
     */
    public CompletableFuture<Map<String, Object>> toggleJob(String jobId, boolean enabled) {
        return store.updateJob(jobId, Map.of("enabled", enabled))
                .thenCompose(job -> scheduler.reload().thenApply(v -> job.toDict()));
    }

    /**
     * Preview the next N fire times for a job.
     *
     * <p>Mirrors Python {@code preview_job}.
     *
     * @param jobId job id
     * @param count number of fire times to preview (clamped 1-50, default 5)
     * @return future of a list of {@code {wake_at, push_at}} dicts
     * @since 0.2.0
     */
    public CompletableFuture<List<Map<String, Object>>> previewJob(String jobId, int count) {
        return store.getJob(jobId).thenApply(job -> {
            if (job == null) {
                throw new IllegalArgumentException("job not found: " + jobId);
            }
            int n = Math.max(1, Math.min(count, 50));
            ZoneId tz = ZoneId.of(job.getTimezone());
            ZonedDateTime pushDt = ZonedDateTime.now(tz);
            List<Map<String, Object>> out = new ArrayList<>();
            ZonedDateTime last = null;
            for (int i = 0; i < n; i++) {
                try {
                    pushDt = cronNextPushDt(job.getCronExpr(), pushDt);
                } catch (Exception e) {
                    break;
                }
                if (last != null && last.equals(pushDt)) {
                    break;
                }
                last = pushDt;
                int wakeOffset = Math.max(0, job.getWakeOffsetSeconds());
                ZonedDateTime wakeDt = pushDt.minusSeconds(wakeOffset);
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("wake_at", wakeDt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
                entry.put("push_at", pushDt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
                out.add(entry);
            }
            return out;
        });
    }

    /**
     * Convenience overload with default count=5.
     *
     * @since 0.2.0
     */
    public CompletableFuture<List<Map<String, Object>>> previewJob(String jobId) {
        return previewJob(jobId, 5);
    }

    /**
     * Trigger an immediate run of a job.
     *
     * <p>Mirrors Python {@code run_now}.
     *
     * @param jobId job id
     * @return future of the run id
     * @since 0.2.0
     */
    public CompletableFuture<String> runNow(String jobId) {
        return scheduler.triggerRunNow(jobId);
    }

    /**
     * Trigger an immediate run, returning run metadata (run_id + session_id).
     *
     * <p>Mirrors Python {@code run_now_info}.
     *
     * @param jobId job id
     * @return map with {@code run_id} and {@code session_id}
     * @since 0.2.5
     */
    public CompletableFuture<Map<String, String>> runNowInfo(String jobId) {
        return scheduler.triggerRunNowInfo(jobId);
    }

    // Internal tool-wrapper methods
    /**
     * Internal tool-wrapper for create_job.
     *
     * <p>Mirrors Python {@code _create_job_tool}.
     */
    @SuppressWarnings("unchecked")
    public CompletableFuture<Map<String, Object>> createJobTool(
            String name, String cronExpr, String timezone, String description,
            String targets, boolean enabled, Integer wakeOffsetSeconds) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", name);
        params.put("cron_expr", cronExpr);
        params.put("timezone", timezone);
        params.put("description", description);
        params.put("targets", targets);
        params.put("enabled", enabled);
        if (wakeOffsetSeconds != null) {
            params.put("wake_offset_seconds", wakeOffsetSeconds);
        }
        return createJob(params);
    }

    /**
     * Internal tool-wrapper for update_job.
     *
     * <p>Mirrors Python {@code _update_job_tool}.
     */
    public CompletableFuture<Map<String, Object>> updateJobTool(String jobId, Map<String, Object> patch) {
        return updateJob(jobId, patch);
    }

    /**
     * Internal tool-wrapper for preview_job.
     *
     * <p>Mirrors Python {@code _preview_job_tool}.
     */
    public CompletableFuture<List<Map<String, Object>>> previewJobTool(String jobId, int count) {
        return previewJob(jobId, count);
    }

    /**
     * Return cron tools registered with the openJiuwen Runner.
     *
     * @return an empty list until a tool adapter is registered
     * @since 0.2.0
     */
    public List<Object> getTools() {
        LOG.warn("[Cron] getTools() stub: openjiuwen.core.foundation.tool not yet translated");
        return List.of();
    }

    // ---------- Helpers ----------

    private static String strOr(Object v, String def) {
        if (v == null) {
            return def;
        }
        return v instanceof String s ? s : String.valueOf(v);
    }

    private static boolean boolOr(Object v, boolean def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof String s) {
            return Boolean.parseBoolean(s);
        }
        return def;
    }

    /**
     * Compute the next fire time after {@code baseDt} for a cron expression.
     *
     * <p>Mirrors Python's module-level {@code _cron_next_push_dt} (used by {@code preview_job} and
     * {@code _validate_schedule}). Uses cron-utils {@link com.cronutils.model.time.ExecutionTime}.
     */
    private static ZonedDateTime cronNextPushDt(String cronExpr, ZonedDateTime baseDt) {
        com.cronutils.model.Cron cron = new com.cronutils.parser.CronParser(
                com.cronutils.model.definition.CronDefinitionBuilder.instanceDefinitionFor(
                        com.cronutils.model.CronType.QUARTZ)).parse(cronExpr);
        com.cronutils.model.time.ExecutionTime et = com.cronutils.model.time.ExecutionTime.forCron(cron);
        java.util.Optional<ZonedDateTime> next = et.nextExecution(baseDt);
        if (next.isEmpty()) {
            throw new SwarmException("failed to find next date for cron: " + cronExpr);
        }
        return next.get();
    }
}

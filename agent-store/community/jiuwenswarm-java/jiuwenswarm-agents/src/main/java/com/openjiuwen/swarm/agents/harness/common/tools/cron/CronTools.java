/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.cron;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent-side cron tools with local {@code cron_jobs.json} as source of truth.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.agents.harness.common.tools.cron.cron_tools.CronTools}
 * (727 lines). Route isolation uses a thread-local route stack (replacing
 * Python's {@code contextvars.ContextVar}) so concurrent threads each carry
 * their own route — {@link #pushCronRoute(CronToolRoute)} / {@link #resetCronRoute(Object)}
 * must be paired (typically in a {@code finally} block).
 *
 * <p><b>RISK 1 — 反向依赖:</b> Python imports {@code jiuwenswarm.gateway.cron.*}
 * and {@code jiuwenswarm.server.runtime.*}. Java agents cannot depend on
 * gateway/server; all gateway/server calls go through the {@link CronBackend}
 * SPI. A {@link NoopCronBackend} stub is used by default.
 * // TODO: gateway module injects real CronBackend implementation
 *
 * <p><b>Async → sync:</b> every Python {@code async def} becomes a plain
 * synchronous Java method.
 *
 * @since 0.2.5
 */
public class CronTools {

    private static final Logger LOG = LoggerFactory.getLogger(CronTools.class);

    /**
     * 按 thread 隔离: 多 session 并发时不能用单例字段存路由, 否则后到的请求会覆盖先到的 session_id.
     * Mirrors Python's {@code _cron_route_ctx: contextvars.ContextVar}.
     */
    private static final ThreadLocal<CronToolRoute> CRON_ROUTE_CTX = new ThreadLocal<>();

    private final CronBackend backend;

    /**
     * Construct with a backend SPI.
     *
     * @param backend cron backend SPI (may be {@code null} → {@link NoopCronBackend})
     */
    public CronTools(CronBackend backend) {
        this.backend = backend != null ? backend : new NoopCronBackend();
    }

    /** Default constructor — uses {@link NoopCronBackend} until gateway injects a real one. */
    public CronTools() {
        this(new NoopCronBackend());
    }

    // ==================== scheduler ====================

    /**
     * Ensure the scheduler is started. Mirrors Python {@code ensure_scheduler()}.
     *
     * @return {@code true} when the scheduler is running
     */
    public boolean ensureScheduler() {
        try {
            return backend.ensureScheduler();
        } catch (Exception exc) {
            LOG.warn("[CronTools] Failed to start scheduler: {}", exc.toString());
            return false;
        }
    }

    /**
     * Reload scheduler if it's running. Mirrors Python {@code _reload_scheduler()}.
     */
    public void reloadScheduler() {
        boolean running = ensureScheduler();
        if (!running) {
            return;
        }
        try {
            backend.reloadScheduler();
            LOG.debug("[CronTools] Scheduler reloaded");
        } catch (Exception exc) {
            LOG.warn("[CronTools] Failed to reload scheduler: {}", exc.toString());
        }
    }

    // ==================== route context ====================

    /**
     * 进入一轮 Agent 执行前调用; 须与 {@link #resetCronRoute(Object)} 配对 (通常在 finally 中).
     * Mirrors Python {@code push_cron_route(route)}.
     *
     * @param route the route to push
     * @return opaque token to pass to {@link #resetCronRoute(Object)}
     */
    public Object pushCronRoute(CronToolRoute route) {
        Object previous = CRON_ROUTE_CTX.get();
        CRON_ROUTE_CTX.set(route == null ? new CronToolRoute() : route);
        return previous;
    }

    /**
     * Reset the route context. Mirrors Python {@code reset_cron_route(token)}.
     *
     * @param token the token returned by {@link #pushCronRoute(CronToolRoute)}
     */
    public void resetCronRoute(Object token) {
        if (token == null) {
            CRON_ROUTE_CTX.remove();
        } else {
            CRON_ROUTE_CTX.set((CronToolRoute) token);
        }
    }

    /**
     * Current route (or default). Mirrors Python {@code _route()}.
     */
    private CronToolRoute route() {
        CronToolRoute r = CRON_ROUTE_CTX.get();
        return r != null ? r : new CronToolRoute();
    }

    // ==================== push / send ====================

    /**
     * Send a cron action split payload to the gateway. Mirrors Python {@code _send_split(action, params)}.
     */
    private Map<String, Object> sendSplit(String action, Map<String, Object> params) {
        CronToolRoute r = route();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("action", action);
        body.put("status", "ok");
        body.put("data", params != null ? new LinkedHashMap<>(params) : new LinkedHashMap<>());
        body.put("message", "");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("request_id", r.getRequestId());
        payload.put("channel_id", r.getChannelId());
        payload.put("session_id", r.getSessionId());
        payload.put("response_kind", "cron");
        payload.put("body", body);
        try {
            backend.sendPush(action, payload);
        } catch (Exception exc) {
            LOG.warn("[CronTools] send_push failed for action={}: {}", action, exc.toString());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("action", action);
        out.put("status", "forwarded");
        out.put("data", null);
        out.put("message", "cron request forwarded to gateway");
        return out;
    }

    /**
     * Send a cron action to the gateway. Mirrors Python {@code _send(action, params)}.
     */
    private Map<String, Object> send(String action, Map<String, Object> params) {
        return sendSplit(action, params);
    }

    // ==================== target channel helpers ====================

    /**
     * Check validity of a target value. Mirrors Python {@code _is_valid_target(value)}.
     */
    private boolean isValidTarget(String value) {
        return backend.isValidTargetChannelId(value);
    }

    /**
     * Resolve the default target channel from the current route channel.
     * Mirrors Python {@code _default_target_from_channel()}.
     */
    private String defaultTargetFromChannel() {
        String channelRaw = resolveChannelId();
        String channel = channelRaw.toLowerCase();
        if (channel.startsWith("feishu_enterprise:")) {
            return backend.normalizeTargetChannelId(channelRaw, "web");
        }
        if (channel.startsWith("feishu")) {
            return "feishu";
        }
        if (channel.startsWith("wecom")) {
            return "wecom";
        }
        if (channel.startsWith("xiaoyi")) {
            return "xiaoyi";
        }
        if (channel.startsWith("whatsapp")) {
            return "whatsapp";
        }
        if (channel.startsWith("wechat")) {
            return "wechat";
        }
        if (channel.startsWith("dingtalk")) {
            return "dingtalk";
        }
        if (channel.startsWith("tui")) {
            return "tui";
        }
        return "web";
    }

    /**
     * Resolve the channel id from the route. Mirrors Python {@code _resolve_channel_id()}.
     */
    private String resolveChannelId() {
        CronToolRoute r = route();
        String channelRaw = r.getChannelId() == null ? "" : r.getChannelId().trim();
        if (!channelRaw.isEmpty()) {
            return channelRaw;
        }
        String requestId = r.getRequestId() == null ? "" : r.getRequestId().trim();
        if (!requestId.contains(":")) {
            return "";
        }
        int idx = requestId.lastIndexOf(':');
        return requestId.substring(idx + 1).trim();
    }

    /**
     * Normalize the targets param. Mirrors Python {@code _normalize_targets_param(raw)}.
     */
    private String normalizeTargetsParam(Object raw) {
        String target = raw == null ? "" : String.valueOf(raw).trim();
        if (isValidTarget(target)) {
            String normalized = backend.normalizeTargetChannelId(target, "web");
            LOG.info(
                    "[CronTools] normalize targets from explicit value: raw={} normalized={} route_channel={}",
                    target, normalized, route().getChannelId());
            return normalized;
        }
        String fallback = defaultTargetFromChannel();
        LOG.info(
                "[CronTools] normalize targets from fallback: raw={} fallback={} route_channel={} request_id={}",
                target, fallback, route().getChannelId(), route().getRequestId());
        return fallback;
    }

    /**
     * Resolve work_mode from request params (strict validation).
     * Mirrors Python {@code _resolve_work_mode_from_params(params, channel_id)}.
     *
     * @return two-element array {@code [work_mode, error_code]}; error_code is {@code null} on success
     */
    private String[] resolveWorkModeFromParams(Map<String, Object> params, String channelId) {
        return backend.resolveRequestWorkMode(params, channelId);
    }

    /**
     * Sync patch payload helper. Mirrors Python {@code _sync_patch_payload(patch)}.
     */
    private static Map<String, Object> syncPatchPayload(Map<String, Object> patch) {
        Map<String, Object> payload = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : patch.entrySet()) {
            if (!"project_dir".equals(e.getKey())) {
                payload.put(e.getKey(), e.getValue());
            }
        }
        if (payload.containsKey("model_name")) {
            Object mn = payload.get("model_name");
            payload.put("model_name", mn == null ? "" : mn);
        }
        return payload;
    }

    // ==================== CRUD: list / get / create / update / delete / toggle / preview / run_now ====================

    /**
     * List all cron jobs. Mirrors Python {@code list_jobs()}.
     *
     * <p>Gives the protected proactive.tick job a {@code protected=true} marker so the
     * LLM can gracefully skip it during batch operations.
     *
     * @return list of job maps
     * @throws Exception when the backend fails
     */
    @ToolDefinition(name = "cron_list_jobs", description = "List all cron jobs.")
    public List<Map<String, Object>> listJobs() throws Exception {
        List<Map<String, Object>> jobs = backend.listJobs();
        List<Map<String, Object>> out = new ArrayList<>();
        if (jobs == null) {
            return out;
        }
        for (Map<String, Object> j : jobs) {
            Map<String, Object> d = j != null ? new LinkedHashMap<>(j) : new LinkedHashMap<>();
            String mode = strOr(d.get("mode")).strip().toLowerCase();
            if ("proactive.tick".equals(mode)) {
                d.put("protected", true);
                d.put("protected_reason",
                        "由主动推荐开关自动维护，不可删除/启停；如需关闭请到设置→主动推荐关闭开关。");
            }
            out.add(d);
        }
        return out;
    }

    /**
     * Get a cron job by id. Mirrors Python {@code get_job(job_id)}.
     *
     * @param jobId job id
     * @return job map or {@code null}
     * @throws Exception when the backend fails
     */
    @ToolDefinition(name = "cron_get_job", description = "Get a cron job by id.")
    public Map<String, Object> getJob(String jobId) throws Exception {
        return backend.getJob(jobId);
    }

    /**
     * Create a cron job. Mirrors Python {@code create_job(params)}.
     *
     * @param params job parameters map
     * @return the created job map
     * @throws Exception when the backend fails
     */
    public Map<String, Object> createJob(Map<String, Object> params) throws Exception {
        Map<String, Object> normalized = params != null ? new LinkedHashMap<>(params) : new LinkedHashMap<>();
        normalized.remove("session_id");
        normalized.put("targets", normalizeTargetsParam(normalized.get("targets")));
        normalized.put("cron_expr", backend.normalizeCronExpr(strOr(normalized.get("cron_expr")).trim()));
        String targetsStr = String.valueOf(normalized.get("targets"));
        LOG.info(
                "[CronTools] create_job: route(channel={} session={} request={}) input.targets={} normalized.targets={}",
                route().getChannelId(), route().getSessionId(), route().getRequestId(),
                params instanceof Map<?, ?> ? ((Map<?, ?>) params).get("targets") : null, targetsStr);

        Map<String, Object> sessionKw = new LinkedHashMap<>();
        CronToolRoute r = route();
        String sid = r.getSessionId();
        if (sid != null && !sid.trim().isEmpty()) {
            sessionKw.put("session_id", sid.trim());
        }
        String chatType = r.getChatType();
        if (chatType != null) {
            sessionKw.put("chat_type", chatType);
        }
        String appId = r.getAppId() == null ? "" : r.getAppId().trim();
        if (!appId.isEmpty()) {
            sessionKw.put("app_id", appId);
        }

        Map<String, Object> modeKw = new LinkedHashMap<>();
        Object modeRaw = normalized.get("mode");
        if (modeRaw != null && !String.valueOf(modeRaw).trim().isEmpty()) {
            modeKw.put("mode", backend.normalizeCronJobMode(modeRaw, "agent"));
        }

        Map<String, Object> modelKw = new LinkedHashMap<>();
        Object modelNameRaw = normalized.get("model_name");
        if (modelNameRaw != null && !String.valueOf(modelNameRaw).trim().isEmpty()) {
            modelKw.put("model_name", backend.validateCronModel(modelNameRaw));
        }

        // project_dir -> project_id follows the same rules as the gateway controller.
        // 用 key presence 区分「未传」和「显式空串」: 显式传 "" 归默认项目,
        // 未传时从 route 上下文取 project_dir (设计文档 §5.1).
        String projectDirVal;
        if (normalized.containsKey("project_dir")) {
            projectDirVal = strOr(normalized.get("project_dir")).trim();
        } else {
            projectDirVal = (r.getProjectDir() == null ? "" : r.getProjectDir()).trim();
        }

        // work_mode 解析 (严格校验, 与 CronController.create_job 保持一致)
        String routeWorkMode = (r.getWorkMode() == null ? "" : r.getWorkMode()).trim();
        if (!normalized.containsKey("work_mode") && !routeWorkMode.isEmpty()) {
            normalized.put("work_mode", routeWorkMode);
        }
        String channelIdVal = resolveChannelId();
        if (channelIdVal.isEmpty()) {
            channelIdVal = "web";
        }
        String[] wm = resolveWorkModeFromParams(normalized, channelIdVal);
        String workMode = wm[0];
        String modeErr = wm[1];
        if (modeErr != null) {
            throw new IllegalArgumentException("invalid work_mode: " + repr(normalized.get("work_mode")));
        }

        // 优先接受显式 project_id (修改计划 §5 链路 B):
        // 1. 真实 project_id 命中 → 从 Project 记录注入精确 work_mode
        // 2. 默认项目 / 不存在 → 按 (work_mode, project_dir) 解析
        String rawProjectId = strOr(normalized.get("project_id")).trim();
        if (rawProjectId.isEmpty()) {
            rawProjectId = (r.getProjectId() == null ? "" : r.getProjectId()).trim();
        }
        Map<String, Object> binding = backend.resolveCronProjectBinding(rawProjectId, projectDirVal, workMode);
        Object bindingError = binding.get("error");
        if (bindingError != null) {
            boolean hidden = Boolean.TRUE.equals(binding.get("hidden"));
            if (hidden) {
                throw new IllegalArgumentException("project not found: " + repr(rawProjectId));
            }
            throw new IllegalArgumentException(String.valueOf(bindingError));
        }
        String resolvedProjectId = strOr(binding.get("project_id"));
        workMode = strOr(binding.get("work_mode"));

        Map<String, Object> createParams = new LinkedHashMap<>();
        putIf(createParams, "id", strOr(normalized.get("id")).trim());
        createParams.put("name", strOr(normalized.get("name")).trim());
        createParams.put("cron_expr", strOr(normalized.get("cron_expr")).trim());
        createParams.put("timezone", strOr(normalized.get("timezone")).strip().isEmpty()
                ? "Asia/Shanghai" : strOr(normalized.get("timezone")).strip());
        createParams.put("description", strOr(normalized.get("description")));
        createParams.put("targets", targetsStr);
        createParams.put("enabled", normalized.getOrDefault("enabled", true));
        createParams.put("wake_offset_seconds", normalized.get("wake_offset_seconds"));
        createParams.put("delete_after_run", normalized.get("delete_after_run"));
        createParams.put("project_id", resolvedProjectId);
        createParams.put("work_mode", workMode);
        createParams.put("user_id", strOr(normalized.get("user_id")).trim());
        createParams.putAll(sessionKw);
        createParams.putAll(modeKw);
        createParams.putAll(modelKw);

        Map<String, Object> job = backend.createJob(createParams);
        try {
            Map<String, Object> syncPayload = job != null ? new LinkedHashMap<>(job) : new LinkedHashMap<>();
            syncPayload.put("project_dir", projectDirVal);
            send("create", syncPayload);
        } catch (Exception exc) {
            LOG.warn("[CronTools] sync create to gateway failed: {}", exc.toString());
        }

        reloadScheduler();
        return job;
    }

    /**
     * Update an existing cron job. Mirrors Python {@code update_job(job_id, patch)}.
     *
     * @param jobId job id
     * @param patch patch map
     * @return the updated job map
     * @throws Exception when the backend fails
     */
    public Map<String, Object> updateJob(String jobId, Map<String, Object> patch) throws Exception {
        Map<String, Object> normalizedPatch = patch != null ? new LinkedHashMap<>(patch) : new LinkedHashMap<>();
        normalizedPatch.remove("session_id");
        if (normalizedPatch.containsKey("cron_expr")) {
            normalizedPatch.put("cron_expr",
                    backend.normalizeCronExpr(strOr(normalizedPatch.get("cron_expr")).trim()));
        }
        if (normalizedPatch.containsKey("targets")) {
            normalizedPatch.put("targets", normalizeTargetsParam(normalizedPatch.get("targets")));
            String t = strOr(normalizedPatch.get("targets")).trim();
            if (t.startsWith("feishu_enterprise:")) {
                String sid = route().getSessionId();
                if (sid != null && !sid.trim().isEmpty()) {
                    normalizedPatch.put("session_id", sid.trim());
                }
            } else {
                normalizedPatch.put("session_id", null);
            }
        }
        if (normalizedPatch.containsKey("mode")) {
            normalizedPatch.put("mode", backend.normalizeCronJobMode(normalizedPatch.get("mode"), "agent"));
        }
        if (normalizedPatch.containsKey("model_name")) {
            normalizedPatch.put("model_name", backend.validateCronModel(normalizedPatch.get("model_name")));
        }

        // work_mode / project_id / project_dir 重解析 (共享 helper):
        // 与 CronController.update_job 共用同一 resolve_cron_job_patch,
        // 确保 AgentTool 与 Web RPC 两条链路逻辑一致.
        Map<String, Object> existing = backend.getJob(jobId);
        if (existing == null) {
            throw new IllegalArgumentException("job not found");
        }
        String channelIdVal = resolveChannelId();
        if (channelIdVal.isEmpty()) {
            channelIdVal = "web";
        }
        backend.resolveCronJobPatch(normalizedPatch, strOr(existing.get("work_mode")), channelIdVal);

        // 仅在 patch 包含 session_id 或 targets 时才更新 chat_type
        // (与 CronController.update_job 一致), 避免无关更新静默覆盖推送路由
        if (normalizedPatch.containsKey("session_id") || normalizedPatch.containsKey("targets")) {
            String chatType = route().getChatType();
            normalizedPatch.put("chat_type", chatType != null ? chatType : null);
        }
        Map<String, Object> job = backend.updateJob(jobId, normalizedPatch);
        try {
            Map<String, Object> sendParams = new LinkedHashMap<>();
            sendParams.put("job_id", jobId);
            sendParams.put("patch", syncPatchPayload(normalizedPatch));
            send("update", sendParams);
        } catch (Exception exc) {
            LOG.warn("[CronTools] sync update to gateway failed: {}", exc.toString());
        }

        reloadScheduler();
        return job;
    }

    /**
     * Delete a cron job by id. Mirrors Python {@code delete_job(job_id)}.
     *
     * @param jobId job id
     * @return {@code true} when deleted
     * @throws Exception when the backend fails
     */
    @ToolDefinition(name = "cron_delete_job", description = "Delete cron job by id. "
            + "Note: jobs with protected=true (from cron_list_jobs) are managed by "
            + "system config and cannot be deleted here; tell the user to toggle the "
            + "corresponding config switch instead.")
    public boolean deleteJob(String jobId) throws Exception {
        boolean deleted = backend.deleteJob(jobId);
        try {
            Map<String, Object> sendParams = new LinkedHashMap<>();
            sendParams.put("job_id", jobId);
            send("delete", sendParams);
        } catch (Exception exc) {
            LOG.warn("[CronTools] sync delete to gateway failed: {}", exc.toString());
        }
        reloadScheduler();
        return deleted;
    }

    /**
     * Enable or disable a cron job. Mirrors Python {@code toggle_job(job_id, enabled)}.
     *
     * <p>proactive.tick job 的开关由 config 的 proactive_recommendation.enabled 驱动,
     * 禁止手动 toggle——否则会与 config 开关不一致. 引导用户去设置关开关.
     *
     * @param jobId   job id
     * @param enabled enabled flag
     * @return the updated job map
     * @throws Exception when the backend fails
     */
    @ToolDefinition(name = "cron_toggle_job", description = "Enable or disable cron job. "
            + "Note: jobs with protected=true cannot be toggled here; they are driven by "
            + "system config.")
    public Map<String, Object> toggleJob(String jobId, boolean enabled) throws Exception {
        Map<String, Object> existing = backend.getJob(jobId);
        if (existing != null) {
            String mode = strOr(existing.get("mode")).strip().toLowerCase();
            if ("proactive.tick".equals(mode)) {
                throw new IllegalStateException(
                        "主动推荐定时任务由设置→主动推荐开关控制，不能手动启停；请到设置→主动推荐操作。");
            }
        }
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("enabled", enabled);
        Map<String, Object> job = backend.updateJob(jobId, patch);
        try {
            Map<String, Object> sendParams = new LinkedHashMap<>();
            sendParams.put("job_id", jobId);
            sendParams.put("enabled", enabled);
            send("toggle", sendParams);
        } catch (Exception exc) {
            LOG.warn("[CronTools] sync toggle to gateway failed: {}", exc.toString());
        }
        reloadScheduler();
        return job;
    }

    /**
     * Preview next runs. Mirrors Python {@code preview_job(job_id, count)}.
     *
     * @param jobId job id
     * @param count number of runs to preview (clamped to 1..50)
     * @return list of {@code {wake_at, push_at}} maps
     * @throws Exception when the backend fails
     */
    @ToolDefinition(name = "cron_preview_job", description = "Preview next runs.")
    public List<Map<String, Object>> previewJob(String jobId, int count) throws Exception {
        Map<String, Object> job = backend.getJob(jobId);
        if (job == null) {
            throw new IllegalArgumentException("job not found");
        }
        int n = Math.max(1, Math.min(count, 50));
        String tzStr = strOr(job.get("timezone")).trim();
        if (tzStr.isEmpty()) {
            tzStr = "Asia/Shanghai";
        }
        ZoneId tz;
        try {
            tz = ZoneId.of(tzStr);
        } catch (Exception e) {
            tz = ZoneId.of("Asia/Shanghai");
        }
        ZonedDateTime base = ZonedDateTime.now(tz);
        List<Map<String, Object>> out = new ArrayList<>();
        ZonedDateTime pushDt = base;
        for (int i = 0; i < n; i++) {
            try {
                long nextMillis = backend.cronNextPushMillis(strOr(job.get("cron_expr")),
                        pushDt.toInstant().toEpochMilli());
                pushDt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nextMillis), tz);
            } catch (Exception exc) {
                String msg = String.valueOf(exc.getMessage());
                if (msg.contains("CroniterBadDateError") || msg.contains("failed to find next date")) {
                    break;
                }
                throw exc;
            }
            if (!out.isEmpty()) {
                String prevPushAt = strOr(out.get(out.size() - 1).get("push_at"));
                String curPushAt = isoFormat(pushDt);
                if (curPushAt.equals(prevPushAt)) {
                    break;
                }
            }
            long wakeOffset = 0;
            Object woo = job.get("wake_offset_seconds");
            if (woo instanceof Number num) {
                wakeOffset = Math.max(0, num.intValue());
            }
            ZonedDateTime wakeDt = pushDt.minus(wakeOffset, ChronoUnit.SECONDS);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("wake_at", isoFormat(wakeDt));
            entry.put("push_at", isoFormat(pushDt));
            out.add(entry);
        }
        return out;
    }

    /**
     * Trigger run now. Mirrors Python {@code run_now(job_id)}.
     *
     * @param jobId job id
     * @return forwarded-status map
     * @throws Exception when the backend fails
     */
    @ToolDefinition(name = "cron_run_now", description = "Trigger run now.")
    public Map<String, Object> runNow(String jobId) throws Exception {
        Map<String, Object> sendParams = new LinkedHashMap<>();
        sendParams.put("job_id", jobId);
        return send("run_now", sendParams);
    }

    // ==================== tool wrappers (mirror _create_job_tool / _update_job_tool / _preview_job_tool) ====================

    /**
     * Create-job tool wrapper. Mirrors Python {@code _create_job_tool(**kwargs)}.
     *
     * @param kwargs keyword arguments map
     * @return the created job map
     * @throws Exception when create fails
     */
    @ToolDefinition(name = "cron_create_job", description = "Create cron job.")
    public Map<String, Object> createJobTool(Map<String, Object> kwargs) throws Exception {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", kwargs.get("name"));
        params.put("cron_expr", kwargs.get("cron_expr"));
        params.put("timezone", kwargs.get("timezone"));
        params.put("targets", kwargs.getOrDefault("targets", ""));
        params.put("enabled", kwargs.getOrDefault("enabled", true));
        params.put("description", kwargs.get("description"));
        Object wakeOffsetSeconds = kwargs.get("wake_offset_seconds");
        if (wakeOffsetSeconds != null) {
            params.put("wake_offset_seconds", wakeOffsetSeconds);
        }
        Object mode = kwargs.get("mode");
        if (mode != null && !String.valueOf(mode).trim().isEmpty()) {
            params.put("mode", mode);
        }
        Object modelName = kwargs.get("model_name");
        if (modelName != null && !String.valueOf(modelName).trim().isEmpty()) {
            params.put("model_name", modelName);
        }
        if (kwargs.containsKey("project_dir") && kwargs.get("project_dir") != null) {
            params.put("project_dir", strOr(kwargs.get("project_dir")).trim());
        }
        if (kwargs.containsKey("project_id") && kwargs.get("project_id") != null) {
            params.put("project_id", strOr(kwargs.get("project_id")).trim());
        }
        if (kwargs.containsKey("work_mode") && kwargs.get("work_mode") != null) {
            params.put("work_mode", strOr(kwargs.get("work_mode")).trim());
        }
        return createJob(params);
    }

    /**
     * Update-job tool wrapper. Mirrors Python {@code _update_job_tool(job_id, patch)}.
     *
     * @param jobId job id
     * @param patch patch map
     * @return the updated job map
     * @throws Exception when update fails
     */
    @ToolDefinition(name = "cron_update_job", description = "Update an existing cron job. Pass job_id and a patch dict with fields to update "
            + "(name, enabled, cron_expr, timezone, description, wake_offset_seconds, "
            + "targets, mode, model_name, project_dir, project_id).")
    public Map<String, Object> updateJobTool(String jobId, Map<String, Object> patch) throws Exception {
        return updateJob(jobId, patch);
    }

    /**
     * Preview-job tool wrapper. Mirrors Python {@code _preview_job_tool(job_id, count)}.
     *
     * @param jobId job id
     * @param count number of runs
     * @return list of run maps
     * @throws Exception when preview fails
     */
    public List<Map<String, Object>> previewJobTool(String jobId, int count) throws Exception {
        return previewJob(jobId, count);
    }

    // ==================== getTools ====================

    /**
     * Build the cron tool suite as {@link LocalFunction} objects carrying rich
     * JSON-schema input params.
     *
     * <p>Mirrors Python {@code get_tools()}. Each {@code make_tool(name, description, input_params, func)}
     * becomes a {@link LocalFunction} wrapping a {@link ToolCard}. The underlying
     * instance methods are also annotated with {@link ToolDefinition @ToolDefinition}
     * per the translation rules, but the {@link LocalFunction} form preserves the
     * exact Python {@code input_params} schema (enums, required, nested properties).
     *
     * @return list of {@link LocalFunction} tool objects
     */
    public List<Object> getTools() {
        List<Object> tools = new ArrayList<>();

        tools.add(makeTool("cron_list_jobs", "List all cron jobs.",
                mapOf("type", "object", "properties", mapOf()),
                inputs -> listJobs()));

        tools.add(makeTool("cron_get_job", "Get a cron job by id.",
                mapOf("type", "object",
                        "properties", mapOf("job_id", mapOf("type", "string")),
                        "required", listOf("job_id")),
                inputs -> getJob(strOr(inputs.get("job_id")))));

        tools.add(makeTool("cron_create_job", "Create cron job.",
                createJobInputParams(),
                inputs -> createJobTool(inputs)));

        tools.add(makeTool("cron_update_job",
                "Update an existing cron job. Pass job_id and a patch dict with fields to update "
                        + "(name, enabled, cron_expr, timezone, description, wake_offset_seconds, "
                        + "targets, mode, model_name, project_dir, project_id).",
                updateJobInputParams(),
                inputs -> {
                    String jobId = strOr(inputs.get("job_id"));
                    Object patchObj = inputs.get("patch");
                    Map<String, Object> patch = patchObj instanceof Map<?, ?> pm
                            ? toStringKeyMap(pm) : new LinkedHashMap<>();
                    return updateJobTool(jobId, patch);
                }));

        tools.add(makeTool("cron_delete_job",
                "Delete cron job by id. "
                        + "Note: jobs with protected=true (from cron_list_jobs) are managed by "
                        + "system config and cannot be deleted here; tell the user to toggle the "
                        + "corresponding config switch instead.",
                mapOf("type", "object",
                        "properties", mapOf("job_id", mapOf("type", "string")),
                        "required", listOf("job_id")),
                inputs -> deleteJob(strOr(inputs.get("job_id")))));

        tools.add(makeTool("cron_toggle_job",
                "Enable or disable cron job. "
                        + "Note: jobs with protected=true cannot be toggled here; they are driven by "
                        + "system config.",
                mapOf("type", "object",
                        "properties", mapOf(
                                "job_id", mapOf("type", "string"),
                                "enabled", mapOf("type", "boolean")),
                        "required", listOf("job_id", "enabled")),
                inputs -> toggleJob(strOr(inputs.get("job_id")),
                        Boolean.TRUE.equals(inputs.get("enabled")))));

        tools.add(makeTool("cron_preview_job", "Preview next runs.",
                mapOf("type", "object",
                        "properties", mapOf(
                                "job_id", mapOf("type", "string"),
                                "count", mapOf("type", "integer")),
                        "required", listOf("job_id")),
                inputs -> {
                    Object c = inputs.get("count");
                    int count = 5;
                    if (c instanceof Number num) {
                        count = num.intValue();
                    }
                    return previewJobTool(strOr(inputs.get("job_id")), count);
                }));

        tools.add(makeTool("cron_run_now", "Trigger run now.",
                mapOf("type", "object",
                        "properties", mapOf("job_id", mapOf("type", "string")),
                        "required", listOf("job_id")),
                inputs -> runNow(strOr(inputs.get("job_id")))));

        return tools;
    }

    /**
     * Build a {@link LocalFunction} tool from a name, description, input-params
     * schema, and a function. Mirrors Python's inner {@code make_tool(...)}.
     */
    private LocalFunction makeTool(String name, String description,
            Map<String, Object> inputParams,
            ThrowingFunction func) {
        ToolCard card = ToolCard.builder()
                .name(name)
                .description(description)
                .inputParams(inputParams)
                .build();
        return new LocalFunction(card, inputs -> {
            try {
                return func.apply(inputs);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    /** Function that may throw checked exceptions. */
    @FunctionalInterface
    interface ThrowingFunction {
        Object apply(Map<String, Object> inputs) throws Exception;
    }

    // ==================== input params schemas (preserved verbatim from Python) ====================

    private Map<String, Object> createJobInputParams() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("name", mapOf("type", "string"));
        properties.put("cron_expr", mapOf("type", "string"));
        properties.put("timezone", mapOf("type", "string"));
        properties.put("description", mapOf("type", "string"));
        properties.put("targets", mapOf("type", "string"));
        properties.put("enabled", mapOf("type", "boolean"));
        properties.put("wake_offset_seconds", mapOf("type", "integer"));
        properties.put("mode", mapOf(
                "type", "string",
                "enum", backend.cronJobModesForTools(),
                "description", "Agent runtime mode when the job runs "
                        + "(agent, team, ...). Default: agent."));
        properties.put("model_name", mapOf(
                "type", "string",
                "description", "Model name or alias to use. Omit for default."));
        properties.put("project_dir", mapOf(
                "type", "string",
                "description", "Absolute path to the project directory. "
                        + "Omit for current session's project."));
        properties.put("project_id", mapOf(
                "type", "string",
                "description", "Explicit project id (takes priority over project_dir). "
                        + "Omit to resolve from project_dir + work_mode."));
        properties.put("work_mode", mapOf(
                "type", "string",
                "enum", listOf("code", "work"),
                "description", "Working mode of the target project (code/work). "
                        + "Defaults to current channel default (tui->code, web->work). "
                        + "Only used when project_id is not provided; ignored if project_id is "
                        + "provided (work_mode inherited from the project)."));
        return mapOf(
                "type", "object",
                "properties", properties,
                "required", listOf("name", "cron_expr", "timezone", "description"));
    }

    private Map<String, Object> updateJobInputParams() {
        Map<String, Object> patchProperties = new LinkedHashMap<>();
        patchProperties.put("name", mapOf("type", "string"));
        patchProperties.put("enabled", mapOf("type", "boolean"));
        patchProperties.put("cron_expr", mapOf("type", "string"));
        patchProperties.put("timezone", mapOf("type", "string"));
        patchProperties.put("description", mapOf("type", "string"));
        patchProperties.put("wake_offset_seconds", mapOf("type", "integer"));
        patchProperties.put("delete_after_run", mapOf("type", "boolean"));
        patchProperties.put("targets", mapOf(
                "type", "string",
                "enum", backend.targetChannelValues(),
                "description", "推送频道：web/tui/feishu/dingtalk/whatsapp/wecom/xiaoyi/wechat"));
        patchProperties.put("mode", mapOf(
                "type", "string",
                "enum", backend.cronJobModesForTools(),
                "description", "Agent runtime mode (agent, team, ...)"));
        patchProperties.put("model_name", mapOf(
                "type", "string",
                "description", "Model name or alias. Set to empty string to reset to default."));
        patchProperties.put("project_dir", mapOf(
                "type", "string",
                "description", "Absolute path to the project directory. Set to empty "
                        + "string for default project. When set, project_id is "
                        + "re-resolved from (work_mode, project_dir)."));
        patchProperties.put("project_id", mapOf(
                "type", "string",
                "description", "Directly patch the project_id (takes priority over "
                        + "project_dir). work_mode is re-injected from the "
                        + "project record. Must reference an existing visible "
                        + "project or a default project (default / default_code)."));
        patchProperties.put("work_mode", mapOf(
                "type", "string",
                "enum", listOf("code", "work"),
                "description", "Disambiguates target project when patching "
                        + "project_dir. Ignored if project_id is patched "
                        + "directly. Not a standalone patchable field."));
        Map<String, Object> patch = mapOf(
                "type", "object",
                "description", "Fields to update (name, enabled, cron_expr, timezone, "
                        + "description, wake_offset_seconds, targets, mode, model_name, "
                        + "project_dir, project_id). work_mode is not accepted as an "
                        + "independent patch field; to change work_mode, patch project_id "
                        + "or project_dir + work_mode (work_mode only disambiguates the "
                        + "target project when resolving project_dir).",
                "properties", patchProperties);
        return mapOf(
                "type", "object",
                "properties", mapOf(
                        "job_id", mapOf("type", "string", "description", "Job id to update"),
                        "patch", patch),
                "required", listOf("job_id", "patch"));
    }

    // ==================== helpers ====================

    /** Null-safe {@code String.valueOf} that returns {@code ""} for {@code null}. */
    private static String strOr(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /** Python {@code repr(x)} approximation for error messages. */
    private static String repr(Object o) {
        if (o == null) {
            return "None";
        }
        if (o instanceof String) {
            return "'" + o + "'";
        }
        return String.valueOf(o);
    }

    /** Build a {@link LinkedHashMap} from alternating key/value pairs. */
    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    /** Build a {@link List} from elements. */
    private static List<Object> listOf(Object... els) {
        List<Object> l = new ArrayList<>();
        for (Object e : els) {
            l.add(e);
        }
        return l;
    }

    /** Put a key/value only when the value is non-null. */
    private static void putIf(Map<String, Object> m, String key, Object value) {
        if (value != null) {
            m.put(key, value);
        }
    }

    /** Coerce a {@code Map<?,?>} to a {@code Map<String,Object>}. */
    private static Map<String, Object> toStringKeyMap(Map<?, ?> in) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : in.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }

    /** ISO-8601 format helper for preview output. */
    private static String isoFormat(ZonedDateTime zdt) {
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(zdt);
    }

    /** Parse an ISO-8601 datetime string defensively; returns {@code null} on failure. */
    private static ZonedDateTime parseIso(String iso, ZoneId fallbackTz) {
        if (iso == null || iso.isBlank()) {
            return null;
        }
        try {
            return ZonedDateTime.parse(iso, DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        } catch (DateTimeParseException e) {
            try {
                return ZonedDateTime.parse(iso, DateTimeFormatter.ISO_DATE_TIME);
            } catch (Exception e2) {
                return null;
            }
        }
    }
}

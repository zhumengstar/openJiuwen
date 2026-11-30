/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.cron;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Host-provided cron backend SPI used by the agent-side {@link CronTools} and
 * {@link CronRuntimeBridge}.
 *
 * <p><b>RISK 1 — 反向依赖 (reverse dependency):</b> The Python
 * {@code jiuwenswarm.agents.harness.common.tools.cron.cron_tools} module
 * reverse-imports {@code jiuwenswarm.gateway.cron.*} and
 * {@code jiuwenswarm.server.runtime.*}. The Java modules are one-directional:
 * the agents module <b>cannot</b> depend on the gateway or server modules.
 * This interface is therefore declared inside the agents module and the
 * gateway module injects a real implementation later. Until then the
 * {@link NoopCronBackend} stub logs warnings and returns null/empty/false so
 * the agents module compiles and runs in isolation.
 *
 * <p>Mirrors the union of the gateway-cron + server-runtime surface that the
 * Python {@code CronTools} class calls directly:
 * <ul>
 *   <li>{@code CronJobStore} — persistent JSON store CRUD</li>
 *   <li>{@code CronSchedulerService} — built-in scheduler start/reload</li>
 *   <li>{@code cron_expr} — {@code normalize_cron_expr}, {@code iso_to_seven_field_cron}</li>
 *   <li>{@code models} — mode/target/model normalization helpers</li>
 *   <li>{@code GatewayPushTransport} — push cron actions to the gateway</li>
 *   <li>{@code server.runtime.session} — work_mode / project-binding / session-metadata</li>
 * </ul>
 *
 * <p>Async → sync: Python declared every store/scheduler/push method
 * {@code async def}; per the translation rules these Java methods are plain
 * synchronous methods.
 *
 * @since 0.2.5
 */
public interface CronBackend {

    // ==================== constants ====================

    /** Canonical default cron job mode (mirrors {@code CRON_JOB_DEFAULT_MODE = "agent"}). */
    String CRON_JOB_DEFAULT_MODE = "agent";

    /** proactive.tick mode identifier — auto-registered, config-driven. */
    String PROACTIVE_TICK_MODE = "proactive.tick";

    // ==================== store: list / get / create / update / delete ====================

    /**
     * List all cron jobs as maps (mirrors {@code CronJobStore.list_jobs()}).
     *
     * @return list of job maps; empty when the store is unavailable
     * @throws Exception when the backend fails
     */
    List<Map<String, Object>> listJobs() throws Exception;

    /**
     * Get a single cron job by id (mirrors {@code CronJobStore.get_job(job_id)}).
     *
     * @param jobId job id
     * @return job map or {@code null} when not found
     * @throws Exception when the backend fails
     */
    Map<String, Object> getJob(String jobId) throws Exception;

    /**
     * Create a cron job (mirrors {@code CronJobStore.create_job(...)}).
     *
     * @param params job parameters map
     * @return the created job map
     * @throws Exception when the backend fails
     */
    Map<String, Object> createJob(Map<String, Object> params) throws Exception;

    /**
     * Update a cron job (mirrors {@code CronJobStore.update_job(job_id, patch)}).
     *
     * @param jobId job id
     * @param patch patch map
     * @return the updated job map
     * @throws Exception when the backend fails
     */
    Map<String, Object> updateJob(String jobId, Map<String, Object> patch) throws Exception;

    /**
     * Delete a cron job (mirrors {@code CronJobStore.delete_job(job_id)}).
     *
     * @param jobId job id
     * @return {@code true} when deleted
     * @throws Exception when the backend fails
     */
    boolean deleteJob(String jobId) throws Exception;

    // ==================== scheduler ====================

    /**
     * Ensure the built-in scheduler is started (mirrors
     * {@code CronSchedulerService.start()}). Returns the running flag.
     *
     * @return {@code true} when the scheduler is running after the call
     * @throws Exception when the backend fails
     */
    boolean ensureScheduler() throws Exception;

    /**
     * Reload the scheduler if it is running (mirrors
     * {@code CronSchedulerService.reload()}).
     *
     * @throws Exception when the backend fails
     */
    void reloadScheduler() throws Exception;

    // ==================== push transport ====================

    /**
     * Send a cron action payload to the gateway (mirrors
     * {@code GatewayPushTransport.send_push(payload)}).
     *
     * @param action action name (create / update / delete / toggle / run_now)
     * @param params body data map
     * @return forwarded-status map (never {@code null})
     * @throws Exception when the push transport fails
     */
    Map<String, Object> sendPush(String action, Map<String, Object> params) throws Exception;

    // ==================== cron expr helpers ====================

    /**
     * Normalize a cron expression to 7-field Quartz format (mirrors
     * {@code normalize_cron_expr(raw)}).
     *
     * @param raw raw cron expression
     * @return normalized 7-field cron string
     */
    String normalizeCronExpr(String raw);

    /**
     * Convert an ISO-8601 timestamp to a 7-field Quartz cron expression
     * (mirrors {@code iso_to_seven_field_cron(at_iso, timezone)}).
     *
     * @param atIso ISO-8601 timestamp
     * @param timezone target timezone
     * @return 7-field Quartz cron string
     */
    String isoToSevenFieldCron(String atIso, String timezone);

    /**
     * Compute the next push datetime for a cron expression (mirrors
     * {@code _cron_next_push_dt(cron_expr, base_dt)}).
     *
     * @param cronExpr cron expression
     * @param baseEpochMillis base datetime as epoch millis
     * @return next push datetime as epoch millis
     * @throws Exception when the expression is invalid or no next date exists
     */
    long cronNextPushMillis(String cronExpr, long baseEpochMillis) throws Exception;

    // ==================== model helpers ====================

    /**
     * Return sorted list of valid cron job modes (mirrors
     * {@code cron_job_modes_for_tools()}).
     *
     * @return sorted mode list
     */
    List<String> cronJobModesForTools();

    /**
     * Normalize and validate a cron job execution mode strictly (mirrors
     * {@code normalize_cron_job_mode(raw, default)}).
     *
     * @param raw raw mode value
     * @param defaultMode default when null/empty
     * @return canonical mode
     */
    String normalizeCronJobMode(Object raw, String defaultMode);

    /**
     * Normalize mode for runtime/persistence; unknown values pass through
     * (mirrors {@code coerce_cron_job_mode(raw, default)}).
     *
     * @param raw raw mode value
     * @param defaultMode default when null/empty
     * @return normalized mode
     */
    String coerceCronJobMode(Object raw, String defaultMode);

    /**
     * Validate a model name/alias (mirrors {@code validate_cron_model(raw)}).
     *
     * @param raw raw model name/alias
     * @return canonical model name, or {@code null} when input is null/empty
     */
    String validateCronModel(Object raw);

    /**
     * Check whether a raw target channel id string is valid (mirrors
     * {@code is_valid_target_channel_id(raw)}).
     *
     * @param raw raw target string
     * @return whether the string is a valid cron target channel id
     */
    boolean isValidTargetChannelId(String raw);

    /**
     * Normalize a raw target channel id string with an explicit default
     * (mirrors {@code normalize_target_channel_id(raw, default)}).
     *
     * @param raw raw target string
     * @param defaultChannel default channel
     * @return normalized target channel id
     */
    String normalizeTargetChannelId(String raw, String defaultChannel);

    // ==================== target channels ====================

    /**
     * Return all cron target channel values (mirrors
     * {@code [channel.value for channel in CronTargetChannel]}).
     *
     * @return list of channel value strings
     */
    List<String> targetChannelValues();

    /** Default web target channel value (mirrors {@code CronTargetChannel.WEB.value}). */
    String WEB_TARGET = "web";

    // ==================== server.runtime session helpers ====================

    /**
     * Resolve the work_mode for a request (mirrors
     * {@code resolve_request_work_mode(params, channel_id)}).
     *
     * @param params request params
     * @param channelId channel id
     * @return two-element array {@code [work_mode, error_code]}; error_code is {@code null} on success
     */
    String[] resolveRequestWorkMode(Map<String, Object> params, String channelId);

    /**
     * Resolve the cron project binding (mirrors
     * {@code resolve_cron_project_binding(project_id, project_dir, work_mode)}).
     *
     * @param projectId project id (may be empty)
     * @param projectDir project dir (may be empty)
     * @param workMode work mode
     * @return binding result map with keys {@code project_id}, {@code work_mode}, {@code error}, {@code hidden}
     */
    Map<String, Object> resolveCronProjectBinding(String projectId, String projectDir, String workMode);

    /**
     * Resolve a cron job patch (mirrors
     * {@code resolve_cron_job_patch(patch, existing_work_mode, resolve_work_mode_fn, channel_id)}).
     *
     * @param patch patch map (mutated in place)
     * @param existingWorkMode existing work mode
     * @param channelId channel id
     * @return the (possibly mutated) patch map
     */
    Map<String, Object> resolveCronJobPatch(Map<String, Object> patch, String existingWorkMode, String channelId);

    /**
     * Get session metadata (mirrors
     * {@code get_session_metadata(session_id, cache_bust=True)}).
     *
     * @param sessionId session id
     * @param cacheBust whether to bypass cache
     * @return session metadata map, or {@code null} when unavailable
     */
    Map<String, Object> getSessionMetadata(String sessionId, boolean cacheBust);

    // ==================== dingtalk routing ====================

    /**
     * Build a dingtalk cron session id from context (mirrors
     * {@code build_dingtalk_cron_session_id_from_context(session_id, metadata)}).
     *
     * @param sessionId session id (may be {@code null})
     * @param metadata request metadata
     * @return bound session id, or {@code null} when not applicable
     */
    String buildDingtalkCronSessionId(String sessionId, Map<String, Object> metadata);

    /**
     * Derive dingtalk chat type from metadata (mirrors
     * {@code dingtalk_chat_type_from_metadata(metadata)}).
     *
     * @param metadata request metadata
     * @return chat type ("group" / "p2p") or {@code null}
     */
    String dingtalkChatTypeFromMetadata(Map<String, Object> metadata);

    // ==================== message handler (wake) ====================

    /**
     * Publish a user message to the message handler (mirrors
     * {@code MessageHandler.publish_user_messages(msg)}). Used by {@code wake}.
     *
     * @param message message map (id, type, channel_id, session_id, params, ...)
     * @throws Exception when the message handler is unavailable or fails
     */
    void publishUserMessage(Map<String, Object> message) throws Exception;

    /**
     * Whether the message handler singleton is available (mirrors
     * {@code MessageHandler.get_instance()} not raising).
     *
     * @return {@code true} when a message handler is running
     */
    boolean isMessageHandlerAvailable();

    // ==================== paths ====================

    /**
     * Get the cron-jobs.json path (mirrors {@code get_cron_jobs_path()}).
     *
     * @return cron jobs path
     */
    Path getCronJobsPath();
}

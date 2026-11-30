/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.cron;

import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * No-op default {@link CronBackend} implementation used until the gateway module
 * injects a real implementation.
 *
 * <p>Every method logs a warning and returns a null/empty/false value so the
 * agents module compiles and runs in isolation. The gateway module will replace
 * this stub by calling {@link CronRuntimeBridge#setBackend(CronBackend)} or by
 * constructing {@link CronTools} with a real backend.
 *
 * <p>// TODO: gateway module injects real CronBackend implementation
 *
 * @since 0.2.5
 */
public class NoopCronBackend implements CronBackend {

    private static final Logger LOG = LoggerFactory.getLogger(NoopCronBackend.class);

    private static final String NOT_INJECTED_MSG =
            "[CronBackend] NoopCronBackend invoked — gateway has not injected a real CronBackend implementation yet";

    @Override
    public List<Map<String, Object>> listJobs() {
        LOG.warn(NOT_INJECTED_MSG);
        return new ArrayList<>();
    }

    @Override
    public Map<String, Object> getJob(String jobId) {
        LOG.warn(NOT_INJECTED_MSG);
        return null;
    }

    @Override
    public Map<String, Object> createJob(Map<String, Object> params) {
        LOG.warn(NOT_INJECTED_MSG);
        return new LinkedHashMap<>(params);
    }

    @Override
    public Map<String, Object> updateJob(String jobId, Map<String, Object> patch) {
        LOG.warn(NOT_INJECTED_MSG);
        return new LinkedHashMap<>(patch);
    }

    @Override
    public boolean deleteJob(String jobId) {
        LOG.warn(NOT_INJECTED_MSG);
        return false;
    }

    @Override
    public boolean ensureScheduler() {
        LOG.warn(NOT_INJECTED_MSG);
        return false;
    }

    @Override
    public void reloadScheduler() {
        LOG.warn(NOT_INJECTED_MSG);
    }

    @Override
    public Map<String, Object> sendPush(String action, Map<String, Object> params) {
        LOG.warn(NOT_INJECTED_MSG);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("action", action);
        out.put("status", "forwarded");
        out.put("data", null);
        out.put("message", "cron request forwarded to gateway (no-op)");
        return out;
    }

    @Override
    public String normalizeCronExpr(String raw) {
        LOG.warn(NOT_INJECTED_MSG);
        return raw == null ? "" : raw.trim();
    }

    @Override
    public String isoToSevenFieldCron(String atIso, String timezone) {
        LOG.warn(NOT_INJECTED_MSG);
        throw new IllegalArgumentException(
                "Cannot convert schedule.at='" + atIso + "' to cron expression: CronBackend not injected");
    }

    @Override
    public long cronNextPushMillis(String cronExpr, long baseEpochMillis) throws Exception {
        LOG.warn(NOT_INJECTED_MSG);
        throw new IllegalStateException("CronBackend not injected; cannot compute next push time");
    }

    @Override
    public List<String> cronJobModesForTools() {
        LOG.warn(NOT_INJECTED_MSG);
        return List.of(CRON_JOB_DEFAULT_MODE);
    }

    @Override
    public String normalizeCronJobMode(Object raw, String defaultMode) {
        LOG.warn(NOT_INJECTED_MSG);
        if (raw == null) {
            return defaultMode;
        }
        String value = String.valueOf(raw).strip().toLowerCase();
        return value.isEmpty() ? defaultMode : value;
    }

    @Override
    public String coerceCronJobMode(Object raw, String defaultMode) {
        LOG.warn(NOT_INJECTED_MSG);
        if (raw == null) {
            return defaultMode;
        }
        String value = String.valueOf(raw).strip().toLowerCase();
        return value.isEmpty() ? defaultMode : value;
    }

    @Override
    public String validateCronModel(Object raw) {
        LOG.warn(NOT_INJECTED_MSG);
        if (raw == null) {
            return null;
        }
        String value = String.valueOf(raw).strip();
        return value.isEmpty() ? null : value;
    }

    @Override
    public boolean isValidTargetChannelId(String raw) {
        LOG.warn(NOT_INJECTED_MSG);
        return false;
    }

    @Override
    public String normalizeTargetChannelId(String raw, String defaultChannel) {
        LOG.warn(NOT_INJECTED_MSG);
        if (raw == null || raw.isEmpty()) {
            return defaultChannel;
        }
        return raw.strip();
    }

    @Override
    public List<String> targetChannelValues() {
        LOG.warn(NOT_INJECTED_MSG);
        return List.of(WEB_TARGET);
    }

    @Override
    public String[] resolveRequestWorkMode(Map<String, Object> params, String channelId) {
        LOG.warn(NOT_INJECTED_MSG);
        // success with empty work_mode (caller falls back to route default)
        return new String[]{"", null};
    }

    @Override
    public Map<String, Object> resolveCronProjectBinding(String projectId, String projectDir, String workMode) {
        LOG.warn(NOT_INJECTED_MSG);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project_id", projectId == null ? "" : projectId);
        out.put("work_mode", workMode == null ? "" : workMode);
        out.put("error", null);
        out.put("hidden", false);
        return out;
    }

    @Override
    public Map<String, Object> resolveCronJobPatch(Map<String, Object> patch, String existingWorkMode, String channelId) {
        LOG.warn(NOT_INJECTED_MSG);
        return patch;
    }

    @Override
    public Map<String, Object> getSessionMetadata(String sessionId, boolean cacheBust) {
        LOG.warn(NOT_INJECTED_MSG);
        return null;
    }

    @Override
    public String buildDingtalkCronSessionId(String sessionId, Map<String, Object> metadata) {
        LOG.warn(NOT_INJECTED_MSG);
        return null;
    }

    @Override
    public String dingtalkChatTypeFromMetadata(Map<String, Object> metadata) {
        LOG.warn(NOT_INJECTED_MSG);
        return null;
    }

    @Override
    public void publishUserMessage(Map<String, Object> message) {
        LOG.warn(NOT_INJECTED_MSG);
    }

    @Override
    public boolean isMessageHandlerAvailable() {
        LOG.warn(NOT_INJECTED_MSG);
        return false;
    }

    @Override
    public Path getCronJobsPath() {
        // Paths is in the common module — available to agents.
        return Paths.getCronJobsPath();
    }
}

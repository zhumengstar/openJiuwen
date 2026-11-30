/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.cron;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.openjiuwen.swarm.common.ModeMatrix;
import com.openjiuwen.swarm.common.WorkMode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Persisted cron job definition.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.cron.models.CronJob} dataclass. Mutable POJO (the Python dataclass
 * is mutable). The {@code targets} field is a string (channel-id string) — not a list of {@link CronTarget} objects
 * — which matches the Python flat representation used by the gateway.
 *
 * @since 0.2.0
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CronJob {

    private String id;
    private String name;
    private boolean enabled;
    @JsonProperty("cron_expr")
    private String cronExpr;
    private String timezone;
    @JsonProperty("wake_offset_seconds")
    private int wakeOffsetSeconds = 300;
    private String description = "";
    private boolean expired;
    private String targets = "";
    @JsonProperty("session_id")
    private String sessionId;
    @JsonProperty("created_at")
    private Double createdAt;
    @JsonProperty("updated_at")
    private Double updatedAt;
    @JsonProperty("chat_type")
    private String chatType;
    private String mode = "agent";
    @JsonProperty("delete_after_run")
    private boolean deleteAfterRun;
    /** Per-job execution timeout override (seconds); null = use defaults. */
    @JsonProperty("timeout_seconds")
    private Integer timeoutSeconds;
    /** Project id the job belongs to; empty string = default project. */
    @JsonProperty("project_id")
    private String projectId = "";
    /** Session id produced by the most recent execution; null if never run. */
    @JsonProperty("last_session_id")
    private String lastSessionId;
    /** Model name used at execution; null = AgentServer default model. */
    @JsonProperty("model_name")
    private String modelName;
    /** Feishu multi-app: the app_id that created this job. */
    @JsonProperty("app_id")
    private String appId = "";
    /** Creator user_id (web-side); passed to faas X-Session-Context at execution. */
    @JsonProperty("user_id")
    private String userId = "";
    /** Work-mode snapshot derived from project_id ("code" / "work"). */
    @JsonProperty("work_mode")
    private String workMode = WorkMode.DEFAULT_WEB_WORK_MODE;

    public CronJob() {
    }

    /**
     * Required-fields constructor.
     *
     * @param id job id
     * @param name name
     * @param cronExpr cron expression
     * @param timezone timezone
     * @param targets target channel id string
     * @since 0.2.0
     */
    public CronJob(String id, String name, String cronExpr, String timezone, String targets) {
        this.id = Objects.requireNonNull(id, "id");
        this.name = Objects.requireNonNull(name, "name");
        this.cronExpr = Objects.requireNonNull(cronExpr, "cron_expr");
        this.timezone = Objects.requireNonNull(timezone, "timezone");
        this.targets = Objects.requireNonNull(targets, "targets");
    }

    /**
     * Serialize to a dict. Always includes: {@code id, name, enabled, expired, cron_expr, timezone,
     * wake_offset_seconds, description, targets, created_at, updated_at}. Conditionally includes truthy
     * {@code session_id, chat_type, mode, delete_after_run}.
     *
     * @since 0.2.0
     */
    public Map<String, Object> toDict() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("enabled", enabled);
        m.put("expired", expired);
        m.put("cron_expr", cronExpr);
        m.put("timezone", timezone);
        m.put("wake_offset_seconds", wakeOffsetSeconds);
        m.put("description", description);
        m.put("targets", targets);
        m.put("created_at", createdAt);
        m.put("updated_at", updatedAt);
        if (sessionId != null && !sessionId.isEmpty()) {
            m.put("session_id", sessionId);
        }
        if (chatType != null && !chatType.isEmpty()) {
            m.put("chat_type", chatType);
        }
        if (mode != null && !mode.isEmpty()) {
            m.put("mode", mode);
        }
        if (deleteAfterRun) {
            m.put("delete_after_run", deleteAfterRun);
        }
        if (timeoutSeconds != null) {
            m.put("timeout_seconds", timeoutSeconds);
        }
        // project_id always output (empty = default project, consistent with SessionInfo.project_id)
        m.put("project_id", projectId != null ? projectId : "");
        // work_mode always output (derived snapshot; consistent with project_id)
        m.put("work_mode", workMode != null && !workMode.isEmpty() ? workMode : WorkMode.DEFAULT_WEB_WORK_MODE);
        if (lastSessionId != null && !lastSessionId.isEmpty()) {
            m.put("last_session_id", lastSessionId);
        }
        if (modelName != null && !modelName.isEmpty()) {
            m.put("model_name", modelName);
        }
        if (appId != null && !appId.isEmpty()) {
            m.put("app_id", appId);
        }
        if (userId != null && !userId.isEmpty()) {
            m.put("user_id", userId);
        }
        return m;
    }

    /**
     * Deserialize from a dict with legacy-field handling and validation.
     *
     * @param data source map
     * @return a new {@link CronJob}
     * @since 0.2.0
     */
    @SuppressWarnings("unchecked")
    public static CronJob fromDict(Map<String, Object> data) {
        CronJob j = new CronJob();
        j.id = requireStr(data.get("id"), "id");
        j.name = requireStr(data.get("name"), "name");
        j.cronExpr = requireStr(data.get("cron_expr"), "cron_expr");
        j.timezone = requireStr(data.get("timezone"), "timezone");
        // wake_offset_seconds
        Object wos = data.get("wake_offset_seconds");
        if (wos instanceof Number n) {
            j.wakeOffsetSeconds = Math.max(0, n.intValue());
        } else if (wos instanceof String s) {
            try {
                j.wakeOffsetSeconds = Math.max(0, Integer.parseInt(s));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("wake_offset_seconds must be int");
            }
        }
        j.description = strOrEmpty(data.get("description"));
        // targets: legacy format was a list of dicts → flatten to string
        Object targetsRaw = data.get("targets");
        String targetsStr;
        if (targetsRaw instanceof java.util.List<?> list) {
            // Legacy: list of CronTarget dicts → join channel_ids with ","
            StringBuilder sb = new StringBuilder();
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    if (sb.length() > 0) {
                        sb.append(",");
                    }
                    sb.append(m.get("channel_id"));
                }
            }
            targetsStr = sb.toString();
        } else if (targetsRaw instanceof String s) {
            targetsStr = s;
        } else {
            targetsStr = "";
        }
        targetsStr = normalizeTargetChannelId(targetsStr);
        if (targetsStr.isEmpty()) {
            throw new IllegalArgumentException("targets is required");
        }
        j.targets = targetsStr;
        j.sessionId = strOrNull(data.get("session_id"));
        j.enabled = boolOr(data.get("enabled"), true);
        j.expired = boolOr(data.get("expired"), false);
        // created_at / updated_at → float or null
        j.createdAt = toFloatOrNull(data.get("created_at"));
        j.updatedAt = toFloatOrNull(data.get("updated_at"));
        j.chatType = strOrNull(data.get("chat_type"));
        Object modeRaw = data.get("mode");
        if (modeRaw == null) {
            j.mode = "agent";
        } else {
            String modeStr = String.valueOf(modeRaw).toLowerCase();
            j.mode = modeStr.isEmpty() ? "agent" : modeStr;
        }
        j.deleteAfterRun = boolOr(data.get("delete_after_run"), false);
        // timeout_seconds: optional override, validated
        Object timeoutRaw = data.get("timeout_seconds");
        if (timeoutRaw != null) {
            j.timeoutSeconds = normalizeCronJobTimeoutSeconds(timeoutRaw);
        }
        // project_id: legacy fallback (none → "")
        Object projectIdRaw = data.get("project_id");
        j.projectId = projectIdRaw instanceof String s ? s.strip() : "";
        // last_session_id: legacy fallback (none → null)
        Object lastSessionIdRaw = data.get("last_session_id");
        j.lastSessionId = (lastSessionIdRaw instanceof String s && !s.isBlank()) ? s.strip() : null;
        // model_name
        Object modelRaw = data.get("model_name");
        j.modelName = (modelRaw instanceof String s && !s.isBlank()) ? s.strip() : null;
        // app_id
        Object appIdRaw = data.get("app_id");
        j.appId = appIdRaw instanceof String s ? s.strip() : "";
        // user_id
        Object userIdRaw = data.get("user_id");
        j.userId = userIdRaw instanceof String s ? s.strip() : "";
        // work_mode: normalize + fallback "work" only (no cross-layer Project lookup here)
        j.workMode = WorkMode.normalizeWorkMode(data.get("work_mode"), WorkMode.DEFAULT_WEB_WORK_MODE);
        return j;
    }

    private static String requireStr(Object v, String field) {
        if (v == null || String.valueOf(v).isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return String.valueOf(v).strip();
    }

    private static String strOrEmpty(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static String strOrNull(Object v) {
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v);
        return s.isEmpty() ? null : s;
    }

    private static boolean boolOr(Object v, boolean def) {
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof String s) {
            return Boolean.parseBoolean(s);
        }
        return def;
    }

    private static Double toFloatOrNull(Object v) {
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        return null;
    }

    /** @see CronTargetChannel */
    private static String normalizeTargetChannelId(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String trimmed = raw.strip();
        if (trimmed.toLowerCase().startsWith("feishu_enterprise:")) {
            String appId = feishuEnterpriseAppId(trimmed);
            return appId.isEmpty() ? "" : "feishu_enterprise:" + appId;
        }
        try {
            return CronTargetChannel.fromValue(trimmed.toLowerCase()).value();
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static String feishuEnterpriseAppId(String s) {
        String[] parts = s.split(":", 2);
        if (parts.length >= 2 && "feishu_enterprise".equalsIgnoreCase(parts[0])) {
            return parts[1].strip();
        }
        return "";
    }

    /**
     * Check whether a raw target channel id string is valid.
     *
     * @param raw raw target string
     * @return whether the string is a valid cron target channel id
     * @since 0.2.0
     */
    public static boolean isValidTargetChannelId(String raw) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        if (raw.toLowerCase().startsWith("feishu_enterprise:")) {
            return !feishuEnterpriseAppId(raw).isEmpty();
        }
        try {
            CronTargetChannel.fromValue(raw.toLowerCase());
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Normalize a raw target channel id string, falling back to {@code "web"}.
     *
     * @param raw raw target string
     * @return normalized target channel id
     * @since 0.2.0
     */
    public static String normalizeTargetChannelIdOrDefault(String raw) {
        return normalizeTargetChannelIdOrDefault(raw, CronTargetChannel.WEB.value());
    }

    /**
     * Normalize a raw target channel id string with an explicit default.
     *
     * @param raw raw target string
     * @param defaultChannel default channel
     * @return normalized target channel id
     * @since 0.2.0
     */
    public static String normalizeTargetChannelIdOrDefault(String raw, String defaultChannel) {
        if (raw == null || raw.isEmpty()) {
            return defaultChannel;
        }
        String trimmed = raw.strip();
        if (trimmed.toLowerCase().startsWith("feishu_enterprise:")) {
            String appId = feishuEnterpriseAppId(trimmed);
            return appId.isEmpty() ? defaultChannel : "feishu_enterprise:" + appId;
        }
        try {
            return CronTargetChannel.fromValue(trimmed.toLowerCase()).value();
        } catch (IllegalArgumentException e) {
            return defaultChannel;
        }
    }

    // ==================== getters / setters ====================

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getCronExpr() {
        return cronExpr;
    }

    public void setCronExpr(String cronExpr) {
        this.cronExpr = cronExpr;
    }

    public String getTimezone() {
        return timezone;
    }

    public void setTimezone(String timezone) {
        this.timezone = timezone;
    }

    public int getWakeOffsetSeconds() {
        return wakeOffsetSeconds;
    }

    public void setWakeOffsetSeconds(int wakeOffsetSeconds) {
        this.wakeOffsetSeconds = Math.max(0, wakeOffsetSeconds);
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description != null ? description : "";
    }

    public boolean isExpired() {
        return expired;
    }

    public void setExpired(boolean expired) {
        this.expired = expired;
    }

    public String getTargets() {
        return targets;
    }

    public void setTargets(String targets) {
        this.targets = targets;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public Double getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Double createdAt) {
        this.createdAt = createdAt;
    }

    public Double getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Double updatedAt) {
        this.updatedAt = updatedAt;
    }

    public String getChatType() {
        return chatType;
    }

    public void setChatType(String chatType) {
        this.chatType = chatType;
    }

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode != null && !mode.isEmpty() ? mode.toLowerCase() : "agent";
    }

    public boolean isDeleteAfterRun() {
        return deleteAfterRun;
    }

    public void setDeleteAfterRun(boolean deleteAfterRun) {
        this.deleteAfterRun = deleteAfterRun;
    }

    public Integer getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(Integer timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public String getProjectId() {
        return projectId;
    }

    public void setProjectId(String projectId) {
        this.projectId = projectId != null ? projectId : "";
    }

    public String getLastSessionId() {
        return lastSessionId;
    }

    public void setLastSessionId(String lastSessionId) {
        this.lastSessionId = lastSessionId;
    }

    public String getModelName() {
        return modelName;
    }

    public void setModelName(String modelName) {
        this.modelName = modelName;
    }

    public String getAppId() {
        return appId;
    }

    public void setAppId(String appId) {
        this.appId = appId != null ? appId : "";
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId != null ? userId : "";
    }

    public String getWorkMode() {
        return workMode;
    }

    public void setWorkMode(String workMode) {
        this.workMode = WorkMode.normalizeWorkMode(workMode, WorkMode.DEFAULT_WEB_WORK_MODE);
    }

    // ==================== timeout / mode helpers ====================

    /** Default execution timeout for normal (non-team) mode, in seconds. */
    public static final int CRON_DEFAULT_TIMEOUT_SECONDS = 60 * 60;
    /** Default execution timeout for team mode, in seconds. */
    public static final int CRON_TEAM_DEFAULT_TIMEOUT_SECONDS = 60 * 60;
    /** Maximum allowed execution timeout, in seconds. */
    public static final int CRON_MAX_TIMEOUT_SECONDS = 72 * 60 * 60;

    /**
     * Validate optional per-job timeout override (seconds).
     *
     * @param raw raw value
     * @return validated timeout
     * @since 0.2.5
     */
    public static Integer normalizeCronJobTimeoutSeconds(Object raw) {
        if (raw == null) {
            return null;
        }
        int value;
        try {
            value = Integer.parseInt(String.valueOf(raw));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("timeout_seconds must be int");
        }
        if (value < 60) {
            throw new IllegalArgumentException("timeout_seconds must be at least 60");
        }
        if (value > CRON_MAX_TIMEOUT_SECONDS) {
            throw new IllegalArgumentException("timeout_seconds must be at most " + CRON_MAX_TIMEOUT_SECONDS);
        }
        return value;
    }

    /**
     * Return effective execution timeout (seconds) for a cron job.
     *
     * @param job the job
     * @return effective timeout
     * @since 0.2.5
     */
    public static double resolveCronJobTimeoutSeconds(CronJob job) {
        if (job.timeoutSeconds != null) {
            return job.timeoutSeconds.doubleValue();
        }
        if (ModeMatrix.isTeamMode(job.mode)) {
            return (double) CRON_TEAM_DEFAULT_TIMEOUT_SECONDS;
        }
        return (double) CRON_DEFAULT_TIMEOUT_SECONDS;
    }

    /**
     * Whether a cron job should run via Team + SwarmFlow streaming.
     *
     * @param mode execution mode
     * @return whether the mode is a team mode
     * @since 0.2.5
     */
    public static boolean isTeamCronMode(String mode) {
        return ModeMatrix.isTeamMode(mode);
    }

    // ==================== mode normalization / validation ====================

    /** All valid cron job execution modes. */
    public static final java.util.Set<String> CRON_JOB_MODES = java.util.Set.of(
            "agent",
            "plan",
            "team",
            "agent.plan",
            "agent.fast",
            "team.plan",
            ModeMatrix.TEAM_PLAN_NORMAL_MODE,
            ModeMatrix.TEAM_PLAN_CODE_MODE,
            "code.team",
            "proactive.tick");

    /** Canonical default when create/update/runtime do not specify mode. */
    public static final String CRON_JOB_DEFAULT_MODE = "agent";

    /** Name max length (aligned with ConfigPanel Agent name field). */
    public static final int CRON_JOB_NAME_MAX_LENGTH = 64;

    /** Description max length (product-confirmed 500). */
    public static final int CRON_JOB_DESCRIPTION_MAX_LENGTH = 500;

    /** Legacy mode aliases → canonical forms. */
    private static final java.util.Map<String, String> CRON_JOB_MODE_ALIASES = java.util.Map.of(
            "plan", "agent",
            "agent.plan", "agent",
            "agent.fast", "agent",
            "team.plan", ModeMatrix.TEAM_PLAN_NORMAL_MODE);

    /**
     * Normalize a targets string to a {@link CronTargetChannel} enum value; defaults to web.
     *
     * @param raw raw targets string
     * @return normalized channel id
     * @since 0.2.5
     */
    public static String normalizeTargetsStr(String raw) {
        return normalizeTargetChannelIdOrDefault(raw, CronTargetChannel.WEB.value());
    }

    /**
     * Normalize and validate a cron job execution mode (strict, for create/update APIs).
     *
     * <p>Legacy aliases (plan / agent.plan / agent.fast) are normalized to {@code "agent"} here,
     * not deferred to runtime (AgentServer) fallback.
     *
     * @param raw raw mode value
     * @param defaultMode default when null/empty
     * @return canonical mode
     * @throws IllegalArgumentException if the mode is invalid
     * @since 0.2.5
     */
    public static String normalizeCronJobMode(Object raw, String defaultMode) {
        if (raw == null) {
            return defaultMode;
        }
        String value = String.valueOf(raw).strip().toLowerCase();
        if (value.isEmpty()) {
            return defaultMode;
        }
        if (!CRON_JOB_MODES.contains(value)) {
            throw new IllegalArgumentException(
                    "Invalid cron job mode " + raw + ". Valid: "
                            + String.join(", ", CRON_JOB_MODES.stream().sorted().toList()));
        }
        return CRON_JOB_MODE_ALIASES.getOrDefault(value, value);
    }

    /**
     * Normalize mode for runtime/persistence; unknown values pass through lowercased.
     *
     * @param raw raw mode value
     * @param defaultMode default when null/empty
     * @return normalized mode
     * @since 0.2.5
     */
    public static String coerceCronJobMode(Object raw, String defaultMode) {
        if (raw == null) {
            return defaultMode;
        }
        String value = String.valueOf(raw).strip().toLowerCase();
        if (value.isEmpty()) {
            return defaultMode;
        }
        return CRON_JOB_MODE_ALIASES.getOrDefault(value, value);
    }

    /**
     * Return sorted list of valid cron job modes (for tool parameter descriptions).
     *
     * @return sorted mode list
     * @since 0.2.5
     */
    public static java.util.List<String> cronJobModesForTools() {
        return CRON_JOB_MODES.stream().sorted().toList();
    }

    /**
     * Cron job schema metadata for clients (TUI/Web); single source for supported modes.
     *
     * @return metadata map with modes, defaults, and limits
     * @since 0.2.5
     */
    public static Map<String, Object> cronJobMetadata() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("modes", cronJobModesForTools());
        m.put("default_mode", CRON_JOB_DEFAULT_MODE);
        m.put("default_timeout_seconds", CRON_DEFAULT_TIMEOUT_SECONDS);
        m.put("default_team_timeout_seconds", CRON_TEAM_DEFAULT_TIMEOUT_SECONDS);
        m.put("max_timeout_seconds", CRON_MAX_TIMEOUT_SECONDS);
        return m;
    }

    /**
     * Validate a model name/alias against configured models.
     *
     * <p>Returns the canonical {@code model_name} if the input matches a configured model entry's
     * {@code model_client_config.model_name} or alias. Only configured models are considered;
     * a miss raises {@code Unknown model}.
     *
     * @param raw raw model name/alias
     * @return canonical model name, or {@code null} if input is null/empty
     * @throws IllegalArgumentException if the model is unknown
     * @since 0.2.5
     */
    public static String validateCronModel(Object raw) {
        if (raw == null) {
            return null;
        }
        String value = String.valueOf(raw).strip();
        if (value.isEmpty()) {
            return null;
        }
        Map<String, Object> entry = com.openjiuwen.swarm.common.Config.getModelConfig(value, null);
        if (entry != null) {
            Object mccObj = entry.get("model_client_config");
            if (mccObj instanceof Map<?, ?> mcc) {
                Object canonicalObj = mcc.get("model_name");
                String canonical = canonicalObj != null ? String.valueOf(canonicalObj).strip() : "";
                return !canonical.isEmpty() ? canonical : value;
            }
        }
        java.util.List<String> available = com.openjiuwen.swarm.common.Config.getModelNames();
        String hint;
        if (available.isEmpty()) {
            hint = "(no models configured)";
        } else {
            int limit = Math.min(20, available.size());
            hint = String.join(", ", available.subList(0, limit));
            if (available.size() > 20) {
                hint += " ... and " + (available.size() - 20) + " more";
            }
        }
        throw new IllegalArgumentException("Unknown model " + value + ". Available models: " + hint);
    }
}

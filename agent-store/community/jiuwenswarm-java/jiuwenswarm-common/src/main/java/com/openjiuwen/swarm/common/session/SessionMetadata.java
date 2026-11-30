/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.session;

import java.time.Instant;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

/** Persisted metadata exposed by the WebUI session RPCs. */
public record SessionMetadata(
        String sessionId,
        String channelId,
        String userId,
        String title,
        String mode,
        String workMode,
        String model,
        String projectId,
        String projectDir,
        String status,
        int messageCount,
        String createdAt,
        String updatedAt,
        double lastMessageAt,
        double lastUserMessageAt,
        boolean processing,
        boolean pinned,
        int pinOrder,
        String cronId,
        String teamName,
        String teamTemplateId) {

    private static final int SCHEMA_VERSION = 1;

    /** Create the initial metadata for a new browser session. */
    public static SessionMetadata create(String sessionId, SessionCreateRequest request) {
        Instant now = Instant.now();
        double epoch = now.toEpochMilli() / 1000.0D;
        return new SessionMetadata(sessionId, request.channelId(), request.userId(), request.title(),
                request.mode(), request.workMode(), request.model(), request.projectId(), request.projectDir(),
                "active", 0, now.toString(), now.toString(), epoch, epoch, false, false, 0, "", "", "");
    }

    /** Return a copy with processing state and a refreshed update timestamp. */
    public SessionMetadata withProcessing(boolean value) {
        Instant now = Instant.now();
        return new SessionMetadata(sessionId, channelId, userId, title, mode, workMode, model,
                projectId, projectDir, value ? "active" : status, messageCount, createdAt, now.toString(),
                lastMessageAt, lastUserMessageAt, value, pinned, pinOrder, cronId, teamName, teamTemplateId);
    }

    /** Return a copy after one history record has been appended. */
    public SessionMetadata afterHistoryRecord(HistoryRecord record) {
        Instant now = Instant.now();
        double messageAt = record.timestamp() > 0 ? record.timestamp() : now.toEpochMilli() / 1000.0D;
        double userAt = "user".equals(record.role()) ? messageAt : lastUserMessageAt;
        String nextTitle = title;
        if ((nextTitle == null || nextTitle.isBlank()) && "user".equals(record.role())) {
            String candidate = record.content().replace('\n', ' ').strip();
            nextTitle = candidate.length() > 100 ? candidate.substring(0, 100) : candidate;
        }
        return new SessionMetadata(sessionId, channelId, userId, nextTitle, mode, workMode, model,
                projectId, projectDir, status, messageCount + 1, createdAt, now.toString(), messageAt, userAt,
                processing, pinned, pinOrder, cronId, teamName, teamTemplateId);
    }

    /** Return a copy with a normalized title without changing activity ordering. */
    public SessionMetadata withTitle(String value) {
        Instant now = Instant.now();
        String normalized = value == null ? "" : value.strip();
        if (normalized.length() > 200) {
            normalized = normalized.substring(0, 200);
        }
        return new SessionMetadata(sessionId, channelId, userId, normalized, mode, workMode, model,
                projectId, projectDir, status, messageCount, createdAt, now.toString(), lastMessageAt,
                lastUserMessageAt, processing, pinned, pinOrder, cronId, teamName, teamTemplateId);
    }

    /** Return a copy with pin state without changing message timestamps. */
    public SessionMetadata withPin(boolean value, int order) {
        Instant now = Instant.now();
        return new SessionMetadata(sessionId, channelId, userId, title, mode, workMode, model,
                projectId, projectDir, status, messageCount, createdAt, now.toString(), lastMessageAt,
                lastUserMessageAt, processing, value, value ? Math.max(1, order) : 0, cronId, teamName,
                teamTemplateId);
    }

    /** Return a copy with its initial project binding. */
    public SessionMetadata withProject(String nextProjectId, String nextProjectDir, String nextWorkMode) {
        Instant now = Instant.now();
        return new SessionMetadata(sessionId, channelId, userId, title, mode, nextWorkMode, model,
                nextProjectId, nextProjectDir, status, messageCount, createdAt, now.toString(), lastMessageAt,
                lastUserMessageAt, processing, pinned, pinOrder, cronId, teamName, teamTemplateId);
    }

    /** Return a copy using the canonical model selected for this session. */
    public SessionMetadata withModel(String nextModel) {
        Instant now = Instant.now();
        String normalized = nextModel == null ? "" : nextModel.strip();
        return new SessionMetadata(sessionId, channelId, userId, title, mode, workMode, normalized,
                projectId, projectDir, status, messageCount, createdAt, now.toString(), lastMessageAt,
                lastUserMessageAt, processing, pinned, pinOrder, cronId, teamName, teamTemplateId);
    }

    /** Return a copy bound to a team; a non-empty binding selects team mode. */
    public SessionMetadata withTeam(String nextTeamName) {
        String normalized = nextTeamName == null ? "" : nextTeamName.strip();
        return withTeam(normalized, normalized.isEmpty() ? "" : teamTemplateId);
    }

    /** Return a copy bound to a concrete team template. */
    public SessionMetadata withTeam(String nextTeamName, String nextTeamTemplateId) {
        Instant now = Instant.now();
        String normalized = nextTeamName == null ? "" : nextTeamName.strip();
        String normalizedTemplate = normalized.isEmpty() || nextTeamTemplateId == null
                ? "" : nextTeamTemplateId.strip();
        String nextMode = normalized.isEmpty() && "team".equals(mode) ? "agent" : (normalized.isEmpty() ? mode : "team");
        return new SessionMetadata(sessionId, channelId, userId, title, nextMode, workMode, model,
                projectId, projectDir, status, messageCount, createdAt, now.toString(), lastMessageAt,
                lastUserMessageAt, processing, pinned, pinOrder, cronId, normalized, normalizedTemplate);
    }

    /** Return a copy whose counters and activity timestamps reflect a rewritten history file. */
    public SessionMetadata withHistory(List<HistoryRecord> records) {
        double nextMessageAt = 0.0D;
        double nextUserAt = 0.0D;
        for (HistoryRecord record : records) {
            nextMessageAt = Math.max(nextMessageAt, record.timestamp());
            if ("user".equals(record.role())) {
                nextUserAt = Math.max(nextUserAt, record.timestamp());
            }
        }
        Instant now = Instant.now();
        return new SessionMetadata(sessionId, channelId, userId, title, mode, workMode, model,
                projectId, projectDir, status, records.size(), createdAt, now.toString(), nextMessageAt,
                nextUserAt, false, pinned, pinOrder, cronId, teamName, teamTemplateId);
    }

    /** Convert to the Python-compatible public JSON shape. */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schema_version", SCHEMA_VERSION);
        out.put("session_id", sessionId);
        out.put("channel_id", channelId);
        out.put("user_id", userId);
        out.put("title", title == null ? "" : title);
        out.put("display_title", title == null || title.isBlank() ? null : title);
        out.put("mode", mode);
        out.put("work_mode", workMode);
        out.put("model", model);
        out.put("project_id", projectId);
        out.put("project_dir", projectDir);
        out.put("status", status);
        out.put("message_count", messageCount);
        out.put("created_at", createdAt);
        out.put("updated_at", updatedAt);
        out.put("last_message_at", lastMessageAt);
        out.put("last_user_message_at", lastUserMessageAt);
        out.put("is_processing", processing);
        out.put("is_active", processing || "active".equals(status));
        out.put("pinned", pinned);
        out.put("pin_order", pinOrder);
        out.put("cron_id", cronId);
        out.put("team_name", teamName);
        out.put("team_template_id", teamTemplateId);
        return out;
    }

    /** Parse metadata written by this implementation or the Python 0.2.5 runtime. */
    public static SessionMetadata fromMap(Map<String, Object> value) {
        String created = string(value.get("created_at"));
        String updated = string(value.get("updated_at"));
        if (created.isEmpty()) {
            created = Instant.now().toString();
        }
        if (updated.isEmpty()) {
            updated = created;
        }
        double updatedEpoch = number(value.get("last_message_at"), instantEpoch(updated));
        return new SessionMetadata(
                string(value.get("session_id")),
                defaultString(value.get("channel_id"), "web"),
                string(value.get("user_id")),
                string(value.get("title")),
                defaultString(value.get("mode"), "agent"),
                defaultString(value.get("work_mode"), "work"),
                string(value.get("model")),
                defaultString(value.get("project_id"), "default"),
                string(value.get("project_dir")),
                defaultString(value.get("status"), "active"),
                integer(value.get("message_count"), 0),
                created,
                updated,
                updatedEpoch,
                number(value.get("last_user_message_at"), updatedEpoch),
                bool(value.get("is_processing")),
                bool(value.get("pinned")),
                integer(value.get("pin_order"), 0),
                string(value.get("cron_id")),
                string(value.get("team_name")),
                string(value.get("team_template_id")));
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static String defaultString(Object value, String fallback) {
        String normalized = string(value);
        return normalized.isEmpty() ? fallback : normalized;
    }

    private static int integer(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(string(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static double number(Object value, double fallback) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(string(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static boolean bool(Object value) {
        return value instanceof Boolean b ? b : Boolean.parseBoolean(string(value));
    }

    private static double instantEpoch(String value) {
        try {
            return Instant.parse(value).toEpochMilli() / 1000.0D;
        } catch (RuntimeException ignored) {
            return Instant.now().toEpochMilli() / 1000.0D;
        }
    }
}

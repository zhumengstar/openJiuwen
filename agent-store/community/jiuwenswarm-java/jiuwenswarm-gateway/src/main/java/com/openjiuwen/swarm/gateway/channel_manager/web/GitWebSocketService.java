/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.web;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.project.ProjectDiffService;
import com.openjiuwen.swarm.common.project.ProjectGitException;
import com.openjiuwen.swarm.common.project.ProjectMetadata;
import com.openjiuwen.swarm.common.project.ProjectStore;
import com.openjiuwen.swarm.common.session.SessionMetadata;
import com.openjiuwen.swarm.common.session.SessionStore;
import org.eclipse.jetty.websocket.api.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Dedicated, session-scoped Git diff subscriptions for {@code /ws/git}. */
final class GitWebSocketService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(GitWebSocketService.class);
    private static final long POLL_MILLIS = 2_000L;
    private static final long DEBOUNCE_MILLIS = 300L;

    private final WebChannel channel;
    private final ProjectStore projectStore;
    private final SessionStore sessionStore;
    private final ProjectDiffService diffService;
    private final ScheduledExecutorService scheduler;
    private final Map<String, Watch> watches = new ConcurrentHashMap<>();
    private final Set<Session> clients = ConcurrentHashMap.newKeySet();
    private final ScheduledFuture<?> pollTask;

    GitWebSocketService(WebChannel channel, ProjectStore projectStore, SessionStore sessionStore,
            ProjectDiffService diffService) {
        this.channel = channel;
        this.projectStore = projectStore;
        this.sessionStore = sessionStore;
        this.diffService = diffService;
        this.scheduler = Executors.newScheduledThreadPool(2,
                com.openjiuwen.swarm.common.concurrent.Threads.daemonFactory("git-diff-watch-"));
        this.pollTask = scheduler.scheduleWithFixedDelay(this::pollSafely,
                POLL_MILLIS, POLL_MILLIS, TimeUnit.MILLISECONDS);
    }

    void open(Session session) {
        clients.add(session);
    }

    void close(Session session) {
        clients.remove(session);
        watches.entrySet().removeIf(entry -> entry.getValue().owner == session);
    }

    @SuppressWarnings("unchecked")
    void handle(Session socket, String raw) {
        Map<String, Object> request;
        try {
            request = Json.MAPPER.readValue(raw, Map.class);
        } catch (Exception error) {
            respond(socket, "", false, Map.of(), "invalid json", "BAD_REQUEST");
            return;
        }
        String requestId = text(request.get("id"));
        String method = text(request.get("method"));
        if (!"req".equals(text(request.get("type"))) || requestId.isEmpty() || method.isEmpty()) {
            respond(socket, requestId, false, Map.of(), "invalid request", "BAD_REQUEST");
            return;
        }
        Map<String, Object> params = request.get("params") instanceof Map<?, ?> rawParams
                ? new LinkedHashMap<>((Map<String, Object>) rawParams) : new LinkedHashMap<>();
        try {
            Map<String, Object> payload = switch (method) {
                case "project.git.diff_watch" -> watchSummary(socket, params);
                case "project.git.diff_files_watch" -> watchFiles(socket, params);
                case "project.git.diff_detail_watch" -> watchDetails(socket, params);
                case "project.git.diff_unwatch" -> unwatch(socket, params);
                case "project.git.discard_turn_changes" -> changeTurn(socket, params, false);
                case "project.git.redo_turn_changes" -> changeTurn(socket, params, true);
                default -> throw new ProjectGitException("BAD_REQUEST", "unknown Git method: " + method);
            };
            respond(socket, requestId, true, payload, null, null);
        } catch (ProjectGitException error) {
            respond(socket, requestId, false, Map.of(), error.getMessage(), error.code());
        } catch (IllegalArgumentException error) {
            respond(socket, requestId, false, Map.of(), error.getMessage(), "BAD_REQUEST");
        } catch (RuntimeException error) {
            LOG.warn("Git WebSocket request failed: method={} message={}", method, error.getMessage());
            respond(socket, requestId, false, Map.of(), "Git request failed", "INTERNAL_ERROR");
        }
    }

    private Map<String, Object> watchSummary(Session owner, Map<String, Object> params) {
        ProjectMetadata project = requireProject(text(params.get("project_id")));
        SessionMetadata session = requireSession(project, text(params.get("session_id")));
        String scope = defaultText(params.get("scope"), "summary");
        if (!"summary".equals(scope)) {
            throw new ProjectGitException("BAD_REQUEST", "diff watch scope must be summary");
        }
        String watchId = UUID.randomUUID().toString();
        boolean includeLastTurn = bool(params.get("include_last_turn"), true);
        Map<String, Object> snapshot = snapshot(project, session.sessionId(), includeLastTurn);
        Watch watch = new Watch(watchId, owner, project, session.sessionId(), includeLastTurn,
                text(snapshot.get("revision")));
        watches.put(watchId, watch);
        return Map.of("watch_id", watchId, "scope", "summary", "snapshot", snapshot);
    }

    private Map<String, Object> watchFiles(Session owner, Map<String, Object> params) {
        Watch watch = requireWatch(owner, params);
        String source = source(params.get("source"));
        watch.filesSource = source;
        Map<String, Object> selected = selectedDiff(watch, source, true, false);
        return Map.of("watch_id", watch.id, "files_scope", Map.of("source", source),
                "revision", watch.lastRevision, "files", map(selected.get("files")));
    }

    private Map<String, Object> watchDetails(Session owner, Map<String, Object> params) {
        Watch watch = requireWatch(owner, params);
        String source = source(params.get("source"));
        List<String> files = requiredStringList(params.get("files"), "files");
        if (files.size() > 50) {
            throw new ProjectGitException("BAD_REQUEST", "at most 50 diff files may be watched");
        }
        watch.detailSource = source;
        watch.detailFiles = Set.copyOf(files);
        Map<String, Object> selected = selectedDiff(watch, source, true, true);
        return Map.of("watch_id", watch.id,
                "detail_scope", Map.of("source", source, "files", files),
                "revision", watch.lastRevision, "files", filterFiles(map(selected.get("files")), watch.detailFiles));
    }

    private Map<String, Object> unwatch(Session owner, Map<String, Object> params) {
        Watch watch = requireWatch(owner, params);
        String scope = defaultText(params.get("scope"), "all");
        switch (scope) {
            case "files" -> watch.filesSource = "";
            case "detail" -> {
                watch.detailSource = "";
                watch.detailFiles = Set.of();
            }
            case "all", "summary" -> watches.remove(watch.id, watch);
            default -> throw new ProjectGitException("BAD_REQUEST", "unknown watch scope");
        }
        return Map.of("watch_id", watch.id, "scope", scope, "removed", true);
    }

    private Map<String, Object> changeTurn(Session owner, Map<String, Object> params, boolean redo) {
        ProjectMetadata project = requireProject(text(params.get("project_id")));
        SessionMetadata session = requireSession(project, text(params.get("session_id")));
        if (session.processing()) {
            throw new ProjectGitException("SESSION_BUSY", "turn changes cannot be modified while the session is active");
        }
        String changeSetId = text(params.get("change_set_id"));
        Integer turnIndex = params.get("turn_index") == null ? null : integer(params.get("turn_index"), -1);
        if (changeSetId.isEmpty() && turnIndex == null) {
            List<Map<String, Object>> latest = diffService.listTurns(session.sessionId(), 1, 0, false, false);
            if (latest.isEmpty()) {
                throw new ProjectGitException("TURN_DIFF_NOT_FOUND", "turn diff was not found");
            }
            changeSetId = text(latest.get(0).get("change_set_id"));
        }
        return redo ? diffService.redo(session.sessionId(), changeSetId, turnIndex)
                : diffService.discard(session.sessionId(), changeSetId, turnIndex);
    }

    private Watch requireWatch(Session owner, Map<String, Object> params) {
        String watchId = text(params.get("watch_id"));
        Watch watch = watches.get(watchId);
        if (watch == null || watch.owner != owner) {
            throw new ProjectGitException("WATCH_NOT_FOUND", "Git diff watch was not found");
        }
        String projectId = text(params.get("project_id"));
        if (!projectId.isEmpty() && !projectId.equals(watch.project.projectId())) {
            throw new ProjectGitException("PROJECT_MISMATCH", "watch belongs to another project");
        }
        if (!projectId.isEmpty()) {
            requireProject(projectId);
        }
        String sessionId = text(params.get("session_id"));
        if (!sessionId.isEmpty() && !sessionId.equals(watch.sessionId)) {
            throw new ProjectGitException("SESSION_PROJECT_MISMATCH", "watch belongs to another session");
        }
        return watch;
    }

    private ProjectMetadata requireProject(String projectId) {
        if (projectStore == null || projectId.isBlank()) {
            throw new ProjectGitException("PROJECT_NOT_FOUND", "project not found");
        }
        ProjectMetadata project = projectStore.get(projectId).filter(value -> !value.hidden()).orElseThrow(
                () -> new ProjectGitException("PROJECT_NOT_FOUND", "project not found"));
        if (!"code".equals(project.workMode())) {
            throw new ProjectGitException("WORK_MODE_MISMATCH", "Git operations require a code project");
        }
        return project;
    }

    private SessionMetadata requireSession(ProjectMetadata project, String sessionId) {
        if (sessionStore == null || sessionId.isBlank()) {
            throw new ProjectGitException("SESSION_NOT_FOUND", "session was not found");
        }
        SessionMetadata session = sessionStore.get(sessionId).orElseThrow(
                () -> new ProjectGitException("SESSION_NOT_FOUND", "session was not found"));
        if (!project.projectId().equals(session.projectId()) || !"code".equals(session.workMode())) {
            throw new ProjectGitException("SESSION_PROJECT_MISMATCH", "session is not bound to this code project");
        }
        return session;
    }

    private Map<String, Object> snapshot(ProjectMetadata project, String sessionId, boolean includeLastTurn) {
        Map<String, Object> value = new LinkedHashMap<>(
                diffService.projectStatus(project, sessionId, true, false));
        if (!includeLastTurn) {
            value.put("last_turn", null);
        }
        value.put("revision", diffService.revision(project, sessionId));
        return value;
    }

    private Map<String, Object> selectedDiff(Watch watch, String source, boolean includeFiles,
            boolean includeHunks) {
        if ("current".equals(source)) {
            return diffService.currentDiff(watch.project, includeFiles, includeHunks);
        }
        List<Map<String, Object>> turns = diffService.listTurns(watch.sessionId, 1, 0,
                includeFiles, includeHunks);
        return turns.isEmpty() ? Map.of("files", Map.of()) : turns.get(0);
    }

    private void pollSafely() {
        for (Watch watch : List.copyOf(watches.values())) {
            if (!watch.owner.isOpen()) {
                watches.remove(watch.id, watch);
                continue;
            }
            try {
                String revision = diffService.revision(watch.project, watch.sessionId);
                if (!revision.equals(watch.lastRevision) && watch.pending.compareAndSet(false, true)) {
                    scheduler.schedule(() -> publishSafely(watch), DEBOUNCE_MILLIS, TimeUnit.MILLISECONDS);
                }
            } catch (RuntimeException error) {
                sendEvent(watch.owner, "project.git.error", Map.of("watch_id", watch.id,
                        "project_id", watch.project.projectId(), "session_id", watch.sessionId,
                        "error", "Git diff refresh failed", "code", "DIFF_REFRESH_FAILED"));
            }
        }
    }

    private void publishSafely(Watch watch) {
        try {
            if (!watches.containsKey(watch.id) || !watch.owner.isOpen()) {
                return;
            }
            Map<String, Object> snapshot = snapshot(watch.project, watch.sessionId, watch.includeLastTurn);
            String revision = text(snapshot.get("revision"));
            if (revision.equals(watch.lastRevision)) {
                return;
            }
            watch.lastRevision = revision;
            Map<String, Object> summary = new LinkedHashMap<>(snapshot);
            summary.put("watch_id", watch.id);
            sendEvent(watch.owner, "project.git.diff_changed", summary);
            if (!watch.filesSource.isBlank()) {
                Map<String, Object> selected = selectedDiff(watch, watch.filesSource, true, false);
                sendEvent(watch.owner, "project.git.diff_files_changed", Map.of(
                        "watch_id", watch.id, "project_id", watch.project.projectId(),
                        "session_id", watch.sessionId, "source", watch.filesSource,
                        "revision", revision, "files", map(selected.get("files"))));
            }
            if (!watch.detailSource.isBlank() && !watch.detailFiles.isEmpty()) {
                Map<String, Object> selected = selectedDiff(watch, watch.detailSource, true, true);
                sendEvent(watch.owner, "project.git.diff_detail_changed", Map.of(
                        "watch_id", watch.id, "project_id", watch.project.projectId(),
                        "session_id", watch.sessionId, "source", watch.detailSource,
                        "revision", revision,
                        "files", filterFiles(map(selected.get("files")), watch.detailFiles)));
            }
        } catch (RuntimeException error) {
            LOG.debug("Git diff publish failed: {}", error.getMessage());
        } finally {
            watch.pending.set(false);
        }
    }

    private void respond(Session socket, String requestId, boolean ok, Map<String, Object> payload,
            String error, String code) {
        channel.sendResponse(socket, requestId, ok, payload, error, code)
                .exceptionally(failure -> {
                    LOG.debug("Git response send failed: {}", failure.getMessage());
                    return null;
                });
    }

    private void sendEvent(Session socket, String event, Map<String, Object> payload) {
        channel.sendEvent(socket, event, payload, null, null).exceptionally(failure -> {
            LOG.debug("Git event send failed: {}", failure.getMessage());
            return null;
        });
    }

    private static String source(Object value) {
        String source = defaultText(value, "current");
        if (!Set.of("current", "last_turn").contains(source)) {
            throw new ProjectGitException("BAD_REQUEST", "diff source must be current or last_turn");
        }
        return source;
    }

    private static Map<String, Object> filterFiles(Map<String, Object> files, Set<String> selected) {
        Map<String, Object> result = new LinkedHashMap<>();
        selected.forEach(path -> result.put(path, files.get(path)));
        return result;
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }

    private static List<String> requiredStringList(Object value, String field) {
        if (!(value instanceof List<?> values) || values.isEmpty()) {
            throw new ProjectGitException("BAD_REQUEST", field + " must be a non-empty array of strings");
        }
        List<String> result = new java.util.ArrayList<>();
        for (Object item : values) {
            if (!(item instanceof String text) || text.isBlank()) {
                throw new ProjectGitException("BAD_REQUEST", field + " must contain only non-empty strings");
            }
            result.add(text.strip());
        }
        return List.copyOf(result);
    }

    private static int integer(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(text(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static boolean bool(Object value, boolean fallback) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        String text = text(value).toLowerCase(java.util.Locale.ROOT);
        if (Set.of("true", "1", "yes").contains(text)) {
            return true;
        }
        if (Set.of("false", "0", "no").contains(text)) {
            return false;
        }
        return fallback;
    }

    private static String defaultText(Object value, String fallback) {
        String normalized = text(value);
        return normalized.isEmpty() ? fallback : normalized;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    @Override
    public void close() {
        pollTask.cancel(false);
        watches.clear();
        clients.clear();
        scheduler.shutdownNow();
    }

    private static final class Watch {
        private final String id;
        private final Session owner;
        private final ProjectMetadata project;
        private final String sessionId;
        private final boolean includeLastTurn;
        private final java.util.concurrent.atomic.AtomicBoolean pending = new java.util.concurrent.atomic.AtomicBoolean();
        private volatile String lastRevision;
        private volatile String filesSource = "";
        private volatile String detailSource = "";
        private volatile Set<String> detailFiles = Set.of();

        private Watch(String id, Session owner, ProjectMetadata project, String sessionId,
                boolean includeLastTurn, String lastRevision) {
            this.id = id;
            this.owner = owner;
            this.project = project;
            this.sessionId = sessionId;
            this.includeLastTurn = includeLastTurn;
            this.lastRevision = lastRevision;
        }
    }
}

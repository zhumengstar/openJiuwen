/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import com.fasterxml.jackson.core.type.TypeReference;
import com.openjiuwen.swarm.common.Json;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Durable Python-0.2.5-compatible team binding catalog.
 *
 * <p>A sidecar file lock protects cross-process updates and replacements are
 * atomic where supported. Invalid data is reported instead of being treated as
 * an empty catalog.
 */
public final class TeamBindingStore {
    /** Filename constraint shared with Python's {@code TEAM_NAME_RE}. */
    public static final Pattern TEAM_NAME_RE = Pattern.compile("^[^/\\\\\\x00-\\x1F\\x7F]{1,64}$");
    private static final int SCHEMA_VERSION = 1;

    private final Path baseDir;
    private final Path catalogPath;
    private final Path lockPath;
    private final ReentrantLock processLock = new ReentrantLock();

    public TeamBindingStore(Path baseDir) {
        Objects.requireNonNull(baseDir, "baseDir");
        try {
            Files.createDirectories(baseDir);
            this.baseDir = baseDir.toRealPath();
        } catch (IOException error) {
            throw failure("Unable to initialize team binding store", error);
        }
        catalogPath = this.baseDir.resolve("bindings.json");
        lockPath = this.baseDir.resolve("bindings.json.lock");
    }

    public Path getBaseDir() {
        return baseDir;
    }

    public Path getCatalogPath() {
        return catalogPath;
    }

    /** Persistence or validation failure with a stable RPC error code. */
    public static final class TeamBindingStoreError extends RuntimeException {
        private final String code;

        public TeamBindingStoreError(String message, String code) {
            super(message);
            this.code = code;
        }

        public TeamBindingStoreError(String message, String code, Throwable cause) {
            super(message, cause);
            this.code = code;
        }

        public String getCode() {
            return code;
        }
    }

    /** Immutable public binding record. */
    public record TeamBinding(String teamName, String templateId, double createdAt, double updatedAt,
            List<String> sessionIds, String lastSessionId, boolean legacy, Map<String, Object> templateSnapshot) {
        public TeamBinding {
            teamName = normalize(teamName);
            templateId = normalize(templateId);
            sessionIds = sessionIds == null ? List.of() : List.copyOf(sessionIds);
            lastSessionId = normalize(lastSessionId);
            templateSnapshot = immutableMap(templateSnapshot);
        }

        static TeamBinding fromMap(String key, Map<String, Object> data) {
            List<String> sessions = new ArrayList<>();
            if (data.get("session_ids") instanceof List<?> values) {
                for (Object value : values) {
                    String id = normalize(value);
                    if (!id.isEmpty() && !sessions.contains(id)) {
                        sessions.add(id);
                    }
                }
            }
            String name = normalize(data.get("team_name"));
            return new TeamBinding(name.isEmpty() ? key : name, normalize(data.get("template_id")),
                    number(data.get("created_at")), number(data.get("updated_at")), sessions,
                    normalize(data.get("last_session_id")), Boolean.TRUE.equals(data.get("legacy")),
                    stringMap(data.get("template_snapshot")));
        }

        public Map<String, Object> toDict() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("team_name", teamName);
            result.put("template_id", templateId);
            result.put("created_at", createdAt);
            result.put("updated_at", updatedAt);
            result.put("session_ids", sessionIds);
            result.put("last_session_id", lastSessionId);
            result.put("legacy", legacy);
            if (!templateSnapshot.isEmpty()) {
                result.put("template_snapshot", templateSnapshot);
            }
            return result;
        }
    }

    public List<TeamBinding> list() {
        return withCatalog(data -> data.values().stream()
                .sorted(Comparator.comparingDouble(TeamBinding::updatedAt).reversed()).toList(), false);
    }

    public TeamBinding get(String teamName) {
        String name = validateName(teamName);
        return withCatalog(data -> data.get(name), false);
    }

    public TeamBinding create(String teamName, String templateId, Map<String, Object> templateSnapshot) {
        String name = validateName(teamName);
        String template = normalize(templateId);
        if (template.isEmpty()) {
            throw new TeamBindingStoreError("template_id is required", "BAD_REQUEST");
        }
        return withCatalog(data -> {
            if (data.containsKey(name)) {
                throw new TeamBindingStoreError("team_name already exists", "CONFLICT");
            }
            double now = epochSeconds();
            TeamBinding binding = new TeamBinding(name, template, now, now, List.of(), "", false,
                    templateSnapshot);
            data.put(name, binding);
            return binding;
        }, true);
    }

    public TeamBinding bindSession(String teamName, String sessionId) {
        String name = validateName(teamName);
        String session = requireIdentifier(sessionId, "session_id");
        return withCatalog(data -> {
            TeamBinding selected = data.get(name);
            if (selected == null) {
                throw new TeamBindingStoreError("team binding not found", "NOT_FOUND");
            }
            double now = epochSeconds();
            for (Map.Entry<String, TeamBinding> entry : new ArrayList<>(data.entrySet())) {
                TeamBinding candidate = entry.getValue();
                if (entry.getKey().equals(name) || !candidate.sessionIds().contains(session)) {
                    continue;
                }
                List<String> remaining = candidate.sessionIds().stream().filter(id -> !id.equals(session)).toList();
                String last = candidate.lastSessionId().equals(session)
                        ? (remaining.isEmpty() ? "" : remaining.getLast()) : candidate.lastSessionId();
                data.put(entry.getKey(), copySessions(candidate, remaining, last, now));
            }
            List<String> sessions = new ArrayList<>(selected.sessionIds());
            if (!sessions.contains(session)) {
                sessions.add(session);
            }
            TeamBinding updated = copySessions(selected, sessions, session, now);
            data.put(name, updated);
            return updated;
        }, true);
    }

    public TeamBinding unbindSession(String sessionId, String teamName) {
        String session = requireIdentifier(sessionId, "session_id");
        String selectedName = normalize(teamName);
        if (!selectedName.isEmpty()) {
            validateName(selectedName);
        }
        return withCatalog(data -> {
            TeamBinding result = null;
            double now = epochSeconds();
            for (Map.Entry<String, TeamBinding> entry : new ArrayList<>(data.entrySet())) {
                if (!selectedName.isEmpty() && !selectedName.equals(entry.getKey())) {
                    continue;
                }
                TeamBinding candidate = entry.getValue();
                if (!candidate.sessionIds().contains(session)) {
                    continue;
                }
                List<String> remaining = candidate.sessionIds().stream().filter(id -> !id.equals(session)).toList();
                String last = candidate.lastSessionId().equals(session)
                        ? (remaining.isEmpty() ? "" : remaining.getLast()) : candidate.lastSessionId();
                TeamBinding updated = copySessions(candidate, remaining, last, now);
                data.put(entry.getKey(), updated);
                if (result == null) {
                    result = updated;
                }
            }
            return result;
        }, true);
    }

    public boolean delete(String teamName) {
        String name = validateName(teamName);
        return withCatalog(data -> data.remove(name) != null, true);
    }

    public static String validateName(String teamName) {
        String value = normalize(teamName);
        if (value.equals(".") || value.equals("..") || !TEAM_NAME_RE.matcher(value).matches()) {
            throw new TeamBindingStoreError(
                    "team_name must be 1-64 characters without path separators or control characters",
                    "BAD_REQUEST");
        }
        return value;
    }

    private <T> T withCatalog(Function<Map<String, TeamBinding>, T> operation, boolean write) {
        processLock.lock();
        try {
            ensureSafeFile(catalogPath);
            try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE,
                    StandardOpenOption.READ, StandardOpenOption.WRITE);
                    FileLock ignored = write ? channel.lock() : channel.lock(0L, Long.MAX_VALUE, true)) {
                Map<String, TeamBinding> data = readCatalog();
                T result = operation.apply(data);
                if (write) {
                    writeCatalog(data);
                }
                return result;
            } catch (IOException error) {
                throw failure("Team binding operation failed", error);
            }
        } finally {
            processLock.unlock();
        }
    }

    private Map<String, TeamBinding> readCatalog() {
        if (!Files.exists(catalogPath, LinkOption.NOFOLLOW_LINKS)) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> root = Json.MAPPER.readValue(catalogPath.toFile(), new TypeReference<>() { });
            Object rawTeams = root.getOrDefault("teams", root);
            if (!(rawTeams instanceof Map<?, ?> teams)) {
                throw new TeamBindingStoreError("team binding catalog must contain an object", "INVALID_ENTITY");
            }
            Map<String, TeamBinding> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : teams.entrySet()) {
                if (!(entry.getValue() instanceof Map<?, ?> raw)) {
                    continue;
                }
                Map<String, Object> value = new LinkedHashMap<>();
                raw.forEach((key, item) -> value.put(String.valueOf(key), item));
                TeamBinding binding = TeamBinding.fromMap(String.valueOf(entry.getKey()), value);
                validateName(binding.teamName());
                result.put(binding.teamName(), binding);
            }
            return result;
        } catch (TeamBindingStoreError error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            throw failure("Unable to read team binding catalog", error);
        }
    }

    private void writeCatalog(Map<String, TeamBinding> data) {
        Map<String, Object> teams = new LinkedHashMap<>();
        data.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(entry -> teams.put(entry.getKey(), entry.getValue().toDict()));
        Path temporary = null;
        try {
            temporary = Files.createTempFile(baseDir, ".bindings-", ".tmp");
            Json.MAPPER.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(),
                    Map.of("version", SCHEMA_VERSION, "teams", teams));
            try {
                Files.move(temporary, catalogPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, catalogPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException error) {
            throw failure("Unable to write team binding catalog", error);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    // Temporary file is not authoritative.
                }
            }
        }
    }

    private void ensureSafeFile(Path path) {
        if (!path.normalize().startsWith(baseDir) || Files.isSymbolicLink(path)) {
            throw new TeamBindingStoreError("Unsafe team binding path", "INVALID_ENTITY");
        }
    }

    private static TeamBinding copySessions(TeamBinding binding, List<String> sessions, String last, double now) {
        return new TeamBinding(binding.teamName(), binding.templateId(), binding.createdAt(), now,
                sessions, last, binding.legacy(), binding.templateSnapshot());
    }

    private static String requireIdentifier(Object value, String field) {
        String normalized = normalize(value);
        if (normalized.isEmpty() || normalized.contains("/") || normalized.contains("\\")
                || normalized.equals(".") || normalized.equals("..")) {
            throw new TeamBindingStoreError(field + " is invalid", "BAD_REQUEST");
        }
        return normalized;
    }

    private static TeamBindingStoreError failure(String message, Throwable cause) {
        return new TeamBindingStoreError(message, "INTERNAL_ERROR", cause);
    }

    private static double epochSeconds() {
        return Instant.now().toEpochMilli() / 1000.0D;
    }

    private static double number(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return value == null ? 0.0D : Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return 0.0D;
        }
    }

    private static String normalize(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> stringMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        return Json.MAPPER.convertValue(map, new TypeReference<Map<String, Object>>() { });
    }

    private static Map<String, Object> immutableMap(Map<String, Object> value) {
        if (value == null || value.isEmpty()) {
            return Map.of();
        }
        return Map.copyOf(Json.MAPPER.convertValue(value, new TypeReference<Map<String, Object>>() { }));
    }
}

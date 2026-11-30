/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import com.fasterxml.jackson.core.type.TypeReference;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.TaskSnapshot;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/** File-backed recoverable team-run snapshots. */
public final class FileTeamRunRepository implements TeamRunRepository {
    private final Path teamsRoot;
    private final ReentrantLock processLock = new ReentrantLock();

    public FileTeamRunRepository(Path teamsRoot) {
        Objects.requireNonNull(teamsRoot, "teamsRoot");
        try {
            Files.createDirectories(teamsRoot);
            this.teamsRoot = teamsRoot.toRealPath();
        } catch (IOException error) {
            throw new TeamRunStoreException("Unable to initialize team run store", error);
        }
    }

    @Override
    public void save(TeamRunSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        Path path = snapshotPath(snapshot.teamId(), snapshot.sessionId(), true);
        locked(path, true, () -> {
            writeAtomic(path, toMap(snapshot));
            return null;
        });
    }

    @Override
    public Optional<TeamRunSnapshot> get(String teamId, String sessionId) {
        Path path = snapshotPath(teamId, sessionId, false);
        return locked(path, false, () -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                ? Optional.of(read(path)) : Optional.empty());
    }

    @Override
    public List<TeamRunSnapshot> recoverable() {
        List<TeamRunSnapshot> result = new ArrayList<>();
        processLock.lock();
        try (var teams = Files.list(teamsRoot)) {
            for (Path team : teams.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isSymbolicLink(path)).toList()) {
                Path runtimeDir = team.resolve("team-workspace/.team-meta/runtime");
                if (!Files.isDirectory(runtimeDir, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(runtimeDir)) {
                    continue;
                }
                try (var snapshots = Files.list(runtimeDir)) {
                    for (Path path : snapshots.filter(candidate -> candidate.getFileName().toString()
                            .endsWith(".json")).toList()) {
                        TeamRunSnapshot snapshot = read(path);
                        if ("active".equals(snapshot.state())) {
                            result.add(snapshot);
                        }
                    }
                }
            }
        } catch (IOException error) {
            throw new TeamRunStoreException("Unable to scan team run snapshots", error);
        } finally {
            processLock.unlock();
        }
        return List.copyOf(result);
    }

    private Path snapshotPath(String teamId, String sessionId, boolean createParent) {
        String team = TeamBindingStore.validateName(teamId);
        String session = identifier(sessionId, "session_id");
        Path teamDir = teamsRoot.resolve(team).normalize();
        Path runtimeDir = teamDir.resolve("team-workspace/.team-meta/runtime").normalize();
        Path path = runtimeDir.resolve(session + ".json").normalize();
        if (!path.startsWith(teamsRoot)) {
            throw new TeamRunStoreException("Unsafe team run path");
        }
        ensureNoSymlink(teamDir, path);
        if (createParent) {
            try {
                Files.createDirectories(runtimeDir);
            } catch (IOException error) {
                throw new TeamRunStoreException("Unable to create team run directory", error);
            }
            ensureNoSymlink(teamDir, path);
        }
        return path;
    }

    private <T> T locked(Path path, boolean exclusive, Operation<T> operation) {
        processLock.lock();
        try {
            if (!Files.exists(path.getParent(), LinkOption.NOFOLLOW_LINKS)) {
                return operation.run();
            }
            Path lockPath = path.getParent().resolve(path.getFileName() + ".lock");
            try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE,
                    StandardOpenOption.READ, StandardOpenOption.WRITE);
                    FileLock ignored = exclusive ? channel.lock() : channel.lock(0, Long.MAX_VALUE, true)) {
                return operation.run();
            } catch (IOException error) {
                throw new TeamRunStoreException("Team run operation failed", error);
            }
        } finally {
            processLock.unlock();
        }
    }

    private static TeamRunSnapshot read(Path path) {
        if (Files.isSymbolicLink(path)) {
            throw new TeamRunStoreException("Symbolic-link team run snapshot is not allowed");
        }
        try {
            Map<String, Object> value = Json.MAPPER.readValue(path.toFile(), new TypeReference<>() { });
            Map<String, MemberSnapshot> members = new LinkedHashMap<>();
            if (value.get("members") instanceof Map<?, ?> rawMembers) {
                rawMembers.forEach((key, raw) -> {
                    Map<String, Object> member = map(raw);
                    String id = text(member.getOrDefault("member_id", key));
                    members.put(id, new MemberSnapshot(id, text(member.get("transport")), text(member.get("state")),
                            text(member.get("request_id")), text(member.get("stream_id")),
                            longValue(member.get("last_sequence")), text(member.get("remote_agent_name")),
                            text(member.get("remote_context_id")), text(member.get("remote_task_id")),
                            text(member.get("terminal_error_code"))));
                });
            }
            Map<String, TaskSnapshot> tasks = new LinkedHashMap<>();
            if (value.get("tasks") instanceof Map<?, ?> rawTasks) {
                rawTasks.forEach((key, raw) -> {
                    Map<String, Object> task = map(raw);
                    String id = text(task.getOrDefault("task_id", key));
                    tasks.put(id, new TaskSnapshot(id, text(task.get("title")), text(task.get("content")),
                            text(task.get("status")), text(task.get("assignee")),
                            stringList(task.get("dependencies")), longValue(task.get("updated_at_epoch_ms"))));
                });
            }
            return new TeamRunSnapshot(integer(value.get("schema_version")), text(value.get("session_id")),
                    text(value.get("tenant_id")), text(value.get("team_id")), text(value.get("owner_request_id")),
                    text(value.get("skill_revision")), text(value.get("state")),
                    longValue(value.get("updated_at_epoch_ms")), members, tasks);
        } catch (IOException | RuntimeException error) {
            throw new TeamRunStoreException("Unable to read team run snapshot", error);
        }
    }

    private static Map<String, Object> toMap(TeamRunSnapshot snapshot) {
        Map<String, Object> members = new LinkedHashMap<>();
        snapshot.members().forEach((id, member) -> members.put(id, Map.ofEntries(
                Map.entry("member_id", member.memberId()), Map.entry("transport", member.transport()),
                Map.entry("state", member.state()), Map.entry("request_id", member.requestId()),
                Map.entry("stream_id", member.streamId()), Map.entry("last_sequence", member.lastSequence()),
                Map.entry("remote_agent_name", safe(member.remoteAgentName())),
                Map.entry("remote_context_id", safe(member.remoteContextId())),
                Map.entry("remote_task_id", safe(member.remoteTaskId())),
                Map.entry("terminal_error_code", safe(member.terminalErrorCode())))));
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("schema_version", snapshot.schemaVersion());
        value.put("session_id", snapshot.sessionId());
        value.put("tenant_id", snapshot.tenantId());
        value.put("team_id", snapshot.teamId());
        value.put("owner_request_id", snapshot.ownerRequestId());
        value.put("skill_revision", snapshot.skillRevision());
        value.put("state", snapshot.state());
        value.put("updated_at_epoch_ms", snapshot.updatedAtEpochMillis());
        value.put("members", members);
        Map<String, Object> tasks = new LinkedHashMap<>();
        snapshot.tasks().forEach((id, task) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("task_id", task.taskId());
            item.put("title", task.title());
            item.put("content", task.content());
            item.put("status", task.status());
            item.put("assignee", safe(task.assignee()));
            item.put("dependencies", task.dependencies());
            item.put("updated_at_epoch_ms", task.updatedAtEpochMillis());
            tasks.put(id, item);
        });
        value.put("tasks", tasks);
        return value;
    }

    private static void writeAtomic(Path path, Map<String, Object> value) {
        Path temporary = null;
        try {
            temporary = Files.createTempFile(path.getParent(), ".runtime-", ".tmp");
            Json.MAPPER.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), value);
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException error) {
            throw new TeamRunStoreException("Unable to write team run snapshot", error);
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

    private void ensureNoSymlink(Path teamDir, Path target) {
        Path cursor = target;
        while (cursor != null && cursor.startsWith(teamsRoot) && !cursor.equals(teamsRoot)) {
            if (Files.isSymbolicLink(cursor)) {
                throw new TeamRunStoreException("Symbolic links are not allowed in team run paths");
            }
            cursor = cursor.getParent();
        }
        if (!teamDir.startsWith(teamsRoot)) {
            throw new TeamRunStoreException("Unsafe team run path");
        }
    }

    private static String identifier(String value, String field) {
        String normalized = text(value);
        if (normalized.isEmpty() || normalized.equals(".") || normalized.equals("..")
                || normalized.contains("/") || normalized.contains("\\")) {
            throw new TeamRunStoreException(field + " is invalid");
        }
        return normalized;
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        return Json.MAPPER.convertValue(source, new TypeReference<Map<String, Object>>() { });
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static int integer(Object value) {
        return value instanceof Number number ? number.intValue() : Integer.parseInt(text(value));
    }

    private static long longValue(Object value) {
        String normalized = text(value);
        return value instanceof Number number ? number.longValue()
                : normalized.isEmpty() ? 0L : Long.parseLong(normalized);
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof Iterable<?> items)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (Object item : items) {
            String normalized = text(item);
            if (!normalized.isEmpty()) {
                result.add(normalized);
            }
        }
        return List.copyOf(result);
    }

    @FunctionalInterface
    private interface Operation<T> {
        T run();
    }

    public static final class TeamRunStoreException extends RuntimeException {
        public TeamRunStoreException(String message) {
            super(message);
        }

        public TeamRunStoreException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}

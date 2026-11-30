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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/** Durable team entity, member metadata, and recoverable runtime snapshot store. */
public final class TeamEntityStore {
    private static final int SCHEMA_VERSION = 2;
    private static final String METADATA_DIRECTORY = ".team-meta";
    private static final String ENTITY_FILE = "team.yaml";

    private final Path baseDir;
    private final ReentrantLock processLock = new ReentrantLock();

    public TeamEntityStore(Path baseDir) {
        Objects.requireNonNull(baseDir, "baseDir");
        try {
            Files.createDirectories(baseDir);
            this.baseDir = baseDir.toRealPath();
        } catch (IOException error) {
            throw failure("Unable to initialize team entity store", error);
        }
    }

    public Path getBaseDir() {
        return baseDir;
    }

    /** Versioned Java adaptation; version 1 Python fields retain their original names. */
    public record TeamEntity(String teamName, String templateId, double createdAt, double updatedAt,
            Map<String, Object> templateSnapshot, Map<String, Map<String, Object>> members,
            Map<String, Object> runtimeSnapshot) {
        public TeamEntity {
            teamName = normalize(teamName);
            templateId = normalize(templateId);
            templateSnapshot = immutableMap(templateSnapshot);
            members = immutableNestedMap(members);
            runtimeSnapshot = immutableMap(runtimeSnapshot);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("version", SCHEMA_VERSION);
            result.put("team_name", teamName);
            result.put("template_id", templateId);
            result.put("created_at", createdAt);
            result.put("updated_at", updatedAt);
            result.put("template_snapshot", templateSnapshot);
            result.put("members", members);
            result.put("runtime_snapshot", runtimeSnapshot);
            return result;
        }

        static TeamEntity fromMap(String fallbackName, Map<String, Object> value) {
            String name = normalize(value.get("team_name"));
            Map<String, Object> template = map(value.get("template_snapshot"));
            if (template.isEmpty()) {
                throw new TeamEntityStoreError("team entity template_snapshot is missing", "INVALID_ENTITY");
            }
            Map<String, Map<String, Object>> members = removeLegacyBlueprintMembers(
                    template, nestedMap(value.get("members")));
            return new TeamEntity(name.isEmpty() ? fallbackName : name, normalize(value.get("template_id")),
                    number(value.get("created_at")), number(value.get("updated_at")), template,
                    members, map(value.get("runtime_snapshot")));
        }
    }

    /** Entity-store failure with a stable public code. */
    public static final class TeamEntityStoreError extends RuntimeException {
        private final String code;

        public TeamEntityStoreError(String message, String code) {
            super(message);
            this.code = code;
        }

        public TeamEntityStoreError(String message, String code, Throwable cause) {
            super(message, cause);
            this.code = code;
        }

        public String getCode() {
            return code;
        }
    }

    public Path entityPath(String teamName) {
        return teamDirectory(teamName).resolve("team-workspace").resolve(METADATA_DIRECTORY).resolve(ENTITY_FILE);
    }

    public boolean exists(String teamName) {
        Path path = entityPath(teamName);
        ensureSafe(path);
        return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
    }

    public TeamEntity get(String teamName) {
        String name = TeamBindingStore.validateName(teamName);
        Path path = entityPath(name);
        ensureSafe(path);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        return locked(path, false, () -> Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                ? read(path, name) : null);
    }

    public TeamEntity write(String teamName, String templateId, Map<String, Object> templateSnapshot,
            Map<String, Map<String, Object>> members, Map<String, Object> runtimeSnapshot) {
        String name = TeamBindingStore.validateName(teamName);
        String template = normalize(templateId);
        if (template.isEmpty()) {
            throw new TeamEntityStoreError("template_id is required", "BAD_REQUEST");
        }
        if (templateSnapshot == null || templateSnapshot.isEmpty()) {
            throw new TeamEntityStoreError("template_snapshot is required", "BAD_REQUEST");
        }
        Path path = entityPath(name);
        return locked(path, true, () -> {
            TeamEntity previous = Files.exists(path, LinkOption.NOFOLLOW_LINKS) ? read(path, name) : null;
            double now = epochSeconds();
            TeamEntity entity = new TeamEntity(name, template,
                    previous == null ? now : previous.createdAt(), now, templateSnapshot, members, runtimeSnapshot);
            writeAtomic(path, entity.toMap());
            return entity;
        });
    }

    public TeamEntity ensure(String teamName, String templateId, Map<String, Object> templateSnapshot) {
        TeamEntity existing = get(teamName);
        return existing == null
                ? write(teamName, templateId, templateSnapshot, Map.of(), Map.of()) : existing;
    }

    /** Atomically add one member without replacing concurrent roster changes. */
    public TeamEntity addMember(String teamName, String memberName, Map<String, Object> memberMetadata) {
        String name = TeamBindingStore.validateName(teamName);
        String member = TeamBindingStore.validateName(memberName);
        if (memberMetadata == null || memberMetadata.isEmpty()) {
            throw new TeamEntityStoreError("member metadata is required", "BAD_REQUEST");
        }
        Path path = entityPath(name);
        return locked(path, true, () -> {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new TeamEntityStoreError("team entity does not exist", "NOT_FOUND");
            }
            TeamEntity previous = read(path, name);
            if (previous.members().containsKey(member)) {
                throw new TeamEntityStoreError("team member already exists", "CONFLICT");
            }
            Map<String, Map<String, Object>> members = new LinkedHashMap<>(previous.members());
            members.put(member, immutableMap(memberMetadata));
            TeamEntity updated = new TeamEntity(name, previous.templateId(), previous.createdAt(), epochSeconds(),
                    previous.templateSnapshot(), members, previous.runtimeSnapshot());
            writeAtomic(path, updated.toMap());
            return updated;
        });
    }

    /** Backward-compatible map load used by translated call sites. */
    public Map<String, Object> load(String teamName) {
        TeamEntity entity = get(teamName);
        return entity == null ? null : entity.toMap();
    }

    /** Backward-compatible save; requires the Python entity fields. */
    public boolean save(String teamName, Map<String, Object> spec) {
        Objects.requireNonNull(spec, "spec");
        String templateId = normalize(spec.get("template_id"));
        Map<String, Object> snapshot = map(spec.get("template_snapshot"));
        write(teamName, templateId, snapshot, nestedMap(spec.get("members")), map(spec.get("runtime_snapshot")));
        return true;
    }

    public boolean delete(String teamName) {
        String name = TeamBindingStore.validateName(teamName);
        Path path = entityPath(name);
        return locked(path, true, () -> {
            try {
                return Files.deleteIfExists(path);
            } catch (IOException error) {
                throw failure("Unable to delete team entity", error);
            }
        });
    }

    /** Delete the complete team directory without following symbolic links. */
    public boolean deleteTeamDirectory(String teamName) {
        Path directory = teamDirectory(teamName);
        processLock.lock();
        try {
            if (Files.isSymbolicLink(directory)) {
                throw new TeamEntityStoreError("Refusing to delete symbolic-link team directory", "INVALID_ENTITY");
            }
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    if (Files.isSymbolicLink(path)) {
                        Files.delete(path);
                    } else {
                        Files.delete(path);
                    }
                }
            } catch (IOException error) {
                throw failure("Unable to delete team directory", error);
            }
            return true;
        } finally {
            processLock.unlock();
        }
    }

    private Path teamDirectory(String teamName) {
        String name = TeamBindingStore.validateName(teamName);
        Path path = baseDir.resolve(name).normalize();
        if (!path.startsWith(baseDir)) {
            throw new TeamEntityStoreError("Unsafe team entity path", "INVALID_ENTITY");
        }
        return path;
    }

    private <T> T locked(Path entityPath, boolean exclusive, Operation<T> operation) {
        processLock.lock();
        try {
            ensureSafe(entityPath);
            Path metadataDir = entityPath.getParent();
            try {
                Files.createDirectories(metadataDir);
                ensureSafe(entityPath);
                Path lockPath = metadataDir.resolve("team.lock");
                try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE,
                        StandardOpenOption.READ, StandardOpenOption.WRITE); FileLock ignored = exclusive
                                ? channel.lock() : channel.lock(0L, Long.MAX_VALUE, true)) {
                    return operation.run();
                }
            } catch (IOException error) {
                throw failure("Team entity operation failed", error);
            }
        } finally {
            processLock.unlock();
        }
    }

    private TeamEntity read(Path path, String name) {
        ensureSafe(path);
        try {
            Map<String, Object> value = Json.MAPPER.readValue(path.toFile(), new TypeReference<>() { });
            TeamEntity entity = TeamEntity.fromMap(name, value);
            if (!name.equals(entity.teamName())) {
                throw new TeamEntityStoreError("team entity name does not match its directory", "INVALID_ENTITY");
            }
            return entity;
        } catch (TeamEntityStoreError error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            throw failure("Unable to read team entity", error);
        }
    }

    private void writeAtomic(Path path, Map<String, Object> value) {
        Path temporary = null;
        try {
            temporary = Files.createTempFile(path.getParent(), ".team-", ".tmp");
            Json.MAPPER.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), value);
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException error) {
            throw failure("Unable to write team entity", error);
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

    private void ensureSafe(Path path) {
        if (!path.normalize().startsWith(baseDir)) {
            throw new TeamEntityStoreError("Unsafe team entity path", "INVALID_ENTITY");
        }
        Path cursor = path;
        while (cursor != null && cursor.startsWith(baseDir) && !cursor.equals(baseDir)) {
            if (Files.isSymbolicLink(cursor)) {
                throw new TeamEntityStoreError("Symbolic links are not allowed in team entity paths",
                        "INVALID_ENTITY");
            }
            cursor = cursor.getParent();
        }
    }

    private static TeamEntityStoreError failure(String message, Throwable cause) {
        return new TeamEntityStoreError(message, "INTERNAL_ERROR", cause);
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

    private static Map<String, Object> immutableMap(Map<String, Object> value) {
        return value == null || value.isEmpty() ? Map.of() : Map.copyOf(value);
    }

    private static Map<String, Map<String, Object>> immutableNestedMap(Map<String, Map<String, Object>> value) {
        if (value == null || value.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        value.forEach((key, item) -> result.put(key, immutableMap(item)));
        return Map.copyOf(result);
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        return Json.MAPPER.convertValue(source, new TypeReference<Map<String, Object>>() { });
    }

    private static Map<String, Map<String, Object>> nestedMap(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put(String.valueOf(key), map(item)));
        return result;
    }

    private static Map<String, Map<String, Object>> removeLegacyBlueprintMembers(Map<String, Object> template,
            Map<String, Map<String, Object>> members) {
        Map<String, Object> agentBlueprints = map(template.get("agents"));
        if (agentBlueprints.isEmpty() || members.isEmpty()) {
            return members;
        }
        Map<String, Map<String, Object>> result = new LinkedHashMap<>(members);
        agentBlueprints.forEach((name, blueprint) -> {
            Map<String, Object> member = result.get(name);
            if (member != null && member.equals(map(blueprint)) && !member.containsKey("member_name")) {
                result.remove(name);
            }
        });
        return result;
    }

    @FunctionalInterface
    private interface Operation<T> {
        T run();
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.evolution;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Path-safe JSON implementation of the durable evolution workflow store. */
public final class FileEvolutionWorkflowStore implements EvolutionWorkflowStore {
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path root;

    /** Create a store rooted below the caller-owned data directory. */
    public FileEvolutionWorkflowStore(Path root) {
        if (root == null) {
            throw new IllegalArgumentException("root is required");
        }
        this.root = root.toAbsolutePath().normalize();
        createDirectories(this.root);
        rejectSymlink(this.root);
    }

    @Override
    public Optional<EvolutionWorkflow> get(String sessionId, String workflowId) {
        validateId(sessionId, "sessionId");
        validateId(workflowId, "workflowId");
        return withSessionLock(sessionId, () -> read(workflowPath(sessionId, workflowId)));
    }

    @Override
    public Optional<EvolutionWorkflow> findByTokenHash(String sessionId, String requestTokenHash) {
        validateId(sessionId, "sessionId");
        if (requestTokenHash == null || requestTokenHash.isBlank()) {
            return Optional.empty();
        }
        return withSessionLock(sessionId, () -> listUnlocked(sessionId).stream()
                .filter(item -> requestTokenHash.equals(item.requestTokenHash())).findFirst());
    }

    @Override
    public List<EvolutionWorkflow> list(String sessionId) {
        validateId(sessionId, "sessionId");
        return withSessionLock(sessionId, () -> listUnlocked(sessionId));
    }

    @Override
    public EvolutionWorkflow create(EvolutionWorkflow workflow) {
        return withSessionLock(workflow.sessionId(), () -> {
            Optional<EvolutionWorkflow> existing = listUnlocked(workflow.sessionId()).stream()
                    .filter(item -> workflow.requestTokenHash().equals(item.requestTokenHash())).findFirst();
            if (existing.isPresent()) {
                return existing.get();
            }
            Path target = workflowPath(workflow.sessionId(), workflow.id());
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("evolution workflow already exists: " + workflow.id());
            }
            writeAtomic(target, workflow.toMap());
            return workflow;
        });
    }

    @Override
    public EvolutionWorkflow update(EvolutionWorkflow workflow, long expectedRevision) {
        return withSessionLock(workflow.sessionId(), () -> {
            EvolutionWorkflow current = read(workflowPath(workflow.sessionId(), workflow.id()))
                    .orElseThrow(() -> new IllegalArgumentException(
                            "evolution workflow not found: " + workflow.id()));
            if (current.revision() != expectedRevision) {
                throw new IllegalStateException("evolution workflow revision conflict");
            }
            writeAtomic(workflowPath(workflow.sessionId(), workflow.id()), workflow.toMap());
            return workflow;
        });
    }

    private List<EvolutionWorkflow> listUnlocked(String sessionId) {
        Path directory = sessionDirectory(sessionId);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        rejectSymlink(directory);
        try (var files = Files.list(directory)) {
            return files.filter(path -> path.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .map(this::readRequired)
                    .sorted(Comparator.comparing(EvolutionWorkflow::createdAt)
                            .thenComparing(EvolutionWorkflow::id))
                    .toList();
        } catch (IOException error) {
            throw storageError("Cannot list evolution workflows", error);
        }
    }

    private EvolutionWorkflow readRequired(Path path) {
        return read(path).orElseThrow(() -> new IllegalStateException("evolution workflow disappeared"));
    }

    private Optional<EvolutionWorkflow> read(Path path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        rejectSymlink(path);
        try {
            Map<String, Object> value = JSON.readValue(Files.readString(path, StandardCharsets.UTF_8),
                    new TypeReference<>() { });
            return Optional.of(EvolutionWorkflow.fromMap(value));
        } catch (IOException | RuntimeException error) {
            throw storageError("Cannot read evolution workflow", error);
        }
    }

    private void writeAtomic(Path target, Map<String, Object> value) {
        Path parent = target.getParent();
        createDirectories(parent);
        rejectSymlink(parent);
        Path temporary = parent.resolve("." + target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            Files.writeString(temporary, JSON.writeValueAsString(value), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException error) {
            throw storageError("Cannot write evolution workflow", error);
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {
                // The target was already published; stale temporary cleanup is best effort.
            }
        }
    }

    private <T> T withSessionLock(String sessionId, Supplier<T> action) {
        Path directory = sessionDirectory(sessionId);
        createDirectories(directory);
        rejectSymlink(directory);
        Path lockPath = directory.resolve(".evolution.lock");
        try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            return action.get();
        } catch (IOException error) {
            throw storageError("Cannot lock evolution workflow store", error);
        }
    }

    private Path sessionDirectory(String sessionId) {
        validateId(sessionId, "sessionId");
        return resolve(root, sessionId);
    }

    private Path workflowPath(String sessionId, String workflowId) {
        validateId(workflowId, "workflowId");
        return resolve(sessionDirectory(sessionId), workflowId + ".json");
    }

    private static Path resolve(Path parent, String child) {
        Path resolved = parent.resolve(child).normalize();
        if (!resolved.startsWith(parent)) {
            throw new IllegalArgumentException("path escapes evolution store");
        }
        return resolved;
    }

    private static void validateId(String value, String field) {
        if (value == null || !SAFE_ID.matcher(value).matches() || value.contains("..")) {
            throw new IllegalArgumentException(field + " contains unsafe characters");
        }
    }

    private static void createDirectories(Path path) {
        try {
            Files.createDirectories(path);
        } catch (IOException error) {
            throw storageError("Cannot create evolution workflow directory", error);
        }
    }

    private static void rejectSymlink(Path path) {
        Path current = path.toAbsolutePath().getRoot();
        for (Path part : path.toAbsolutePath().normalize()) {
            current = current.resolve(part);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                throw new IllegalArgumentException("symbolic links are not allowed in the evolution store");
            }
        }
    }

    private static IllegalStateException storageError(String message, Throwable cause) {
        return new IllegalStateException(message, cause);
    }
}

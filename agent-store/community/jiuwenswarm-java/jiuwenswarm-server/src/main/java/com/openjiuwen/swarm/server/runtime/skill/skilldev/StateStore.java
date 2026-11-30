/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * SkillDev task-state persistence layer.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/store.py}
 * (84 lines) in Java per AGENTS.md 5.2 'one capability per commit'.
 * The local-filesystem implementation is self-contained and ports
 * 1-to-1; the interface is intentionally typed as {@code Map<String,
 * Object>} so callers can pass a {@code SkillDevState}-shaped map
 * without depending on the still-blocked SkillDevState record.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>All methods: migrated.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class StateStore {

    private static final Logger LOG = LoggerFactory.getLogger(StateStore.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String STATE_FILENAME = "state.json";
    private static final Pattern SAFE_TASK_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final ConcurrentMap<Path, ReentrantLock> JVM_LOCKS = new ConcurrentHashMap<>();

    private final Path baseDir;

    public StateStore(String baseDir) {
        this.baseDir = Paths.get(baseDir);
    }

    public StateStore(Path baseDir) {
        this.baseDir = baseDir.toAbsolutePath().normalize();
    }

    /** Resolves the {@code state.json} path for a task. */
    public Path stateFile(String taskId) {
        String safeId = requireTaskId(taskId);
        Path file = baseDir.resolve(safeId).resolve(STATE_FILENAME).normalize();
        if (!file.startsWith(baseDir)) {
            throw new SkillDevStoreException("TASK_PATH_UNSAFE", "Task path escapes the state root");
        }
        return file;
    }

    /**
     * Persist a state map to disk. Mirrors Python's
     * {@code save_state}.
     */
    public void saveState(String taskId, Map<String, Object> state) {
        Path file = stateFile(taskId);
        ReentrantLock jvmLock = JVM_LOCKS.computeIfAbsent(file, ignored -> new ReentrantLock());
        jvmLock.lock();
        try {
            Files.createDirectories(file.getParent());
            rejectSymbolicLinks(file);
            Path lockFile = file.resolveSibling(".state.lock");
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock ignored = channel.lock()) {
                Path temporary = file.resolveSibling(".state.tmp-" + UUID.randomUUID());
                try {
                    MAPPER.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), state);
                    try {
                        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException ignoredMove) {
                        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(temporary);
                }
            }
            LOG.debug("[StateStore] checkpoint saved: task_id={} stage={}",
                    taskId, state.get("stage"));
        } catch (IOException ex) {
            throw new SkillDevStoreException("STATE_WRITE_FAILED", "Failed to save task state", ex);
        } finally {
            jvmLock.unlock();
        }
    }

    /**
     * Load a state map from disk, or return empty when the file does
     * not exist. Mirrors Python's
     * {@code load_state}.
     */
    public Map<String, Object> loadState(String taskId) {
        Path file = stateFile(taskId);
        if (!Files.exists(file)) {
            LOG.warn("[StateStore] state not found: task_id={}", taskId);
            return Map.of();
        }
        try {
            rejectSymbolicLinks(file);
            @SuppressWarnings("unchecked")
            Map<String, Object> data =
                    (Map<String, Object>) MAPPER.readValue(file.toFile(), Map.class);
            LOG.debug("[StateStore] state loaded: task_id={} stage={}", taskId,
                    data.get("stage"));
            return data;
        } catch (IOException ex) {
            throw new SkillDevStoreException("STATE_READ_FAILED", "Failed to load task state", ex);
        }
    }

    /**
     * Synchronous load for non-async callers (e.g. status queries).
     * Mirrors Python's {@code load_state_sync}.
     */
    public Map<String, Object> loadStateSync(String taskId) {
        Path file = stateFile(taskId);
        if (!Files.exists(file)) {
            return Map.of();
        }
        try {
            rejectSymbolicLinks(file);
            @SuppressWarnings("unchecked")
            Map<String, Object> data =
                    (Map<String, Object>) MAPPER.readValue(file.toFile(), Map.class);
            return data;
        } catch (IOException ex) {
            throw new SkillDevStoreException("STATE_READ_FAILED", "Failed to load task state", ex);
        }
    }

    /**
     * List all task ids that have a checkpoint. Mirrors Python's
     * {@code list_tasks}.
     */
    public List<String> listTasks() {
        if (!Files.exists(baseDir) || !Files.isDirectory(baseDir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(baseDir)) {
            return stream
                    .filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> !Files.isSymbolicLink(path))
                    .filter(d -> Files.isRegularFile(d.resolve(STATE_FILENAME), LinkOption.NOFOLLOW_LINKS))
                    .map(d -> d.getFileName().toString())
                    .filter(id -> SAFE_TASK_ID.matcher(id).matches())
                    .sorted()
                    .toList();
        } catch (IOException ex) {
            LOG.warn("[StateStore] listTasks failed: {}", ex.getMessage());
            return List.of();
        }
    }

    private void rejectSymbolicLinks(Path file) throws IOException {
        if (Files.exists(baseDir, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(baseDir)) {
            throw new SkillDevStoreException("TASK_PATH_UNSAFE", "State root cannot be a symbolic link");
        }
        Path taskDir = file.getParent();
        if (Files.exists(taskDir, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(taskDir)) {
            throw new SkillDevStoreException("TASK_PATH_UNSAFE", "Task directory cannot be a symbolic link");
        }
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(file)) {
            throw new SkillDevStoreException("TASK_PATH_UNSAFE", "State file cannot be a symbolic link");
        }
        if (Files.exists(baseDir) && !taskDir.toRealPath().startsWith(baseDir.toRealPath())) {
            throw new SkillDevStoreException("TASK_PATH_UNSAFE", "Task directory escapes the state root");
        }
    }

    private static String requireTaskId(String taskId) {
        String value = taskId == null ? "" : taskId.trim();
        if (!SAFE_TASK_ID.matcher(value).matches() || value.equals(".") || value.equals("..")) {
            throw new SkillDevStoreException("TASK_ID_INVALID", "Invalid SkillDev task id");
        }
        return value;
    }

    /** Typed persistence failure surfaced by the SkillDev RPC boundary. */
    public static final class SkillDevStoreException extends RuntimeException {
        private final String code;

        public SkillDevStoreException(String code, String message) {
            super(message);
            this.code = code;
        }

        public SkillDevStoreException(String code, String message, Throwable cause) {
            super(message, cause);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }
}

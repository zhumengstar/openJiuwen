/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.project;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.session.FileSessionStore;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** Persistent current and per-turn Git diff service shared by Gateway and AgentServer. */
public final class ProjectDiffService {
    private static final int MAX_FILES = 50;
    private static final int MAX_FILE_BYTES = 1024 * 1024;
    private static final int MAX_HUNK_LINES = 400;
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(15);
    private static final Map<Path, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    private final Path sessionsRoot;
    private final Path locksRoot;

    /** Use the standard cross-process session directory. */
    public ProjectDiffService() {
        this(Paths.getAgentSessionsDir());
    }

    /** Use an explicit session root, primarily for tests. */
    public ProjectDiffService(Path sessionsRoot) {
        try {
            Path root = sessionsRoot.toAbsolutePath().normalize();
            Files.createDirectories(root);
            this.sessionsRoot = root.toRealPath();
            Path locks = this.sessionsRoot.resolve(".code-turn-locks");
            Files.createDirectories(locks);
            this.locksRoot = locks.toRealPath();
        } catch (IOException error) {
            throw new ProjectGitException("DIFF_STORE_FAILED", "diff store cannot be initialized");
        }
    }

    /** Capture the repository state immediately before one Code turn. */
    public TurnCapture beginTurn(String sessionId, ProjectMetadata project, String requestId,
            String userMessageId, String prompt) {
        FileSessionStore.validateSessionId(sessionId);
        Path root = repositoryRoot(project);
        Set<String> dirtyPaths = changedPaths(root);
        Map<String, FileState> before = new LinkedHashMap<>();
        for (String path : limited(dirtyPaths)) {
            before.put(path, readState(root, path));
        }
        String head = gitOptional(root, "rev-parse", "HEAD").strip();
        String branch = gitOptional(root, "symbolic-ref", "--quiet", "--short", "HEAD").strip();
        return new TurnCapture(sessionId, project.projectId(), root, requestId, userMessageId,
                preview(prompt), head, branch, before, dirtyPaths, Instant.now());
    }

    /** Persist the net file operations and visible diff produced by a completed Code turn. */
    public Map<String, Object> completeTurn(TurnCapture capture, String assistantMessageId, String status) {
        if (capture == null) {
            return Map.of();
        }
        Set<String> afterDirty = changedPaths(capture.repoRoot());
        Set<String> candidates = new LinkedHashSet<>(capture.dirtyPaths());
        candidates.addAll(afterDirty);
        Map<String, Change> changes = new LinkedHashMap<>();
        for (String path : limited(candidates)) {
            FileState before = capture.before().get(path);
            if (before == null) {
                before = headState(capture.repoRoot(), capture.baseHead(), path);
            }
            FileState after = readState(capture.repoRoot(), path);
            if (!before.sameContent(after)) {
                changes.put(path, new Change(path, before, after));
            }
        }
        return withSessionLock(capture.sessionId(), () -> persistTurn(capture, assistantMessageId, status, changes));
    }

    /** Return current working-tree diff plus the latest persisted session turn. */
    public Map<String, Object> projectStatus(ProjectMetadata project, String sessionId,
            boolean includeFiles, boolean includeHunks) {
        ProjectGitStatus git = new ProjectGitInspector().inspect(project);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("project_id", project.projectId());
        result.put("session_id", emptyToNull(sessionId));
        result.put("work_mode", project.workMode());
        result.put("repo", repoPayload(git));
        result.put("current", git.git() ? currentDiff(project, includeFiles, includeHunks) : null);
        List<Map<String, Object>> turns = sessionId == null || sessionId.isBlank()
                ? List.of() : listTurns(sessionId, 1, 0, includeFiles, includeHunks);
        result.put("last_turn", turns.isEmpty() ? null : turns.get(0));
        result.put("generated_at", now());
        return result;
    }

    /** Return the current working-tree diff against HEAD, including untracked files. */
    public Map<String, Object> currentDiff(ProjectMetadata project, boolean includeFiles, boolean includeHunks) {
        Path root = repositoryRoot(project);
        String head = gitOptional(root, "rev-parse", "HEAD").strip();
        Map<String, Change> changes = new LinkedHashMap<>();
        for (String path : limited(changedPaths(root))) {
            FileState before = headState(root, head, path);
            FileState after = readState(root, path);
            if (!before.sameContent(after)) {
                changes.put(path, new Change(path, before, after));
            }
        }
        return diffPayload("working_tree", changes, includeFiles, includeHunks);
    }

    /** Return persisted turn diffs, newest first, with cursor pagination. */
    public List<Map<String, Object>> listTurns(String sessionId, int requestedLimit, int requestedCursor,
            boolean includeFiles, boolean includeHunks) {
        FileSessionStore.validateSessionId(sessionId);
        int cursor = Math.max(0, requestedCursor);
        List<Map<String, Object>> index = withSessionLock(sessionId, () -> readIndex(sessionId));
        index.sort(Comparator.comparingInt(entry -> -integer(entry.get("turn_index"))));
        int from = Math.min(cursor, index.size());
        int limit = requestedLimit <= 0 ? index.size() : Math.min(requestedLimit, 200);
        int to = Math.min(index.size(), from + limit);
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> entry : index.subList(from, to)) {
            Map<String, Object> snapshot = readSnapshot(sessionId, text(entry.get("change_set_id")));
            if (!snapshot.isEmpty()) {
                result.add(publicTurn(snapshot, includeFiles, includeHunks));
            }
        }
        return List.copyOf(result);
    }

    /** Return one turn selected by change-set ID or turn index. */
    public Map<String, Object> turn(String sessionId, String changeSetId, Integer turnIndex,
            boolean includeFiles, boolean includeHunks) {
        FileSessionStore.validateSessionId(sessionId);
        if (changeSetId != null && !changeSetId.isBlank()) {
            return publicTurn(readSnapshot(sessionId, safeChangeSetId(changeSetId)), includeFiles, includeHunks);
        }
        return listTurns(sessionId, 0, 0, includeFiles, includeHunks).stream()
                .filter(value -> integer(value.get("turn_index")) == (turnIndex == null ? -1 : turnIndex))
                .findFirst().orElse(Map.of());
    }

    /** Restore files to their pre-turn state with conflict checks. */
    public Map<String, Object> discard(String sessionId, String changeSetId, Integer turnIndex) {
        return applySavedState(sessionId, changeSetId, turnIndex, false);
    }

    /** Reapply files from a previously discarded turn with conflict checks. */
    public Map<String, Object> redo(String sessionId, String changeSetId, Integer turnIndex) {
        return applySavedState(sessionId, changeSetId, turnIndex, true);
    }

    /** Stable digest used by the debounced watcher. */
    public String revision(ProjectMetadata project, String sessionId) {
        Map<String, Object> stable = new LinkedHashMap<>(projectStatus(project, sessionId, true, false));
        stable.remove("generated_at");
        return "gitdiff:" + digest(Json.stringify(stable));
    }

    private Map<String, Object> persistTurn(TurnCapture capture, String assistantMessageId, String status,
            Map<String, Change> changes) {
        List<Map<String, Object>> index = readIndex(capture.sessionId());
        int turnIndex = index.stream().mapToInt(entry -> integer(entry.get("turn_index"))).max().orElse(0) + 1;
        String changeSetId = UUID.randomUUID().toString();
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("kind", "conversation_turn");
        snapshot.put("change_set_id", changeSetId);
        snapshot.put("turn_index", turnIndex);
        snapshot.put("request_id", capture.requestId());
        snapshot.put("user_message_id", capture.userMessageId());
        snapshot.put("assistant_message_id", text(assistantMessageId));
        snapshot.put("timestamp", capture.startedAt().toString());
        snapshot.put("user_prompt_preview", capture.promptPreview());
        snapshot.put("repo_root", capture.repoRoot().toString());
        snapshot.put("branch", emptyToNull(capture.branch()));
        snapshot.put("base_head", emptyToNull(capture.baseHead()));
        snapshot.put("status", value(status, "completed"));
        snapshot.put("changes", serializeChanges(changes));
        snapshot.put("file_operations", fileOperations(changes));
        snapshot.putAll(diffPayloadFields(changes, true, true));
        writeAtomic(snapshotPath(capture.sessionId(), changeSetId), snapshot);
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("change_set_id", changeSetId);
        entry.put("turn_index", turnIndex);
        entry.put("status", value(status, "completed"));
        index.add(entry);
        writeAtomic(indexPath(capture.sessionId()), index);
        return publicTurn(snapshot, true, true);
    }

    private Map<String, Object> applySavedState(String sessionId, String changeSetId, Integer turnIndex,
            boolean redo) {
        FileSessionStore.validateSessionId(sessionId);
        return withSessionLock(sessionId, () -> {
            Map<String, Object> selected = findStoredTurn(sessionId, changeSetId, turnIndex);
            if (selected.isEmpty()) {
                throw new ProjectGitException("TURN_DIFF_NOT_FOUND", "turn diff was not found");
            }
            Path root = canonicalRoot(text(selected.get("repo_root")));
            Map<String, Change> changes = deserializeChanges(selected.get("changes"));
            List<String> written = new ArrayList<>();
            List<String> deleted = new ArrayList<>();
            List<Map<String, Object>> errors = new ArrayList<>();
            for (Change change : changes.values()) {
                FileState expected = redo ? change.before() : change.after();
                FileState replacement = redo ? change.after() : change.before();
                FileState actual = readState(root, change.path());
                if (!actual.sameContent(expected)) {
                    errors.add(Map.of("file_path", change.path(), "code", "FILE_CHANGED",
                            "message", "file changed after the recorded turn"));
                    continue;
                }
                try {
                    writeState(root, change.path(), replacement);
                    if (replacement.present()) {
                        written.add(change.path());
                    } else {
                        deleted.add(change.path());
                    }
                } catch (IOException | IllegalArgumentException error) {
                    errors.add(Map.of("file_path", change.path(), "code", "RESTORE_FAILED",
                            "message", "file state could not be restored"));
                }
            }
            selected.put("status", errors.isEmpty() ? (redo ? "completed" : "discarded") : "partial");
            writeAtomic(snapshotPath(sessionId, text(selected.get("change_set_id"))), selected);
            updateIndexStatus(sessionId, text(selected.get("change_set_id")), text(selected.get("status")));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("session_id", sessionId);
            result.put("turn_index", integer(selected.get("turn_index")));
            result.put("change_set_id", selected.get("change_set_id"));
            result.put(redo ? "redone_files" : "restored_files", written);
            result.put("deleted_files", deleted);
            result.put("errors", errors);
            if (!redo) {
                result.put("file_ops_truncated", false);
                result.put("global_file_ops_truncated", false);
            }
            result.put("partial", !errors.isEmpty());
            return result;
        });
    }

    private Map<String, Object> findStoredTurn(String sessionId, String changeSetId, Integer turnIndex) {
        if (changeSetId != null && !changeSetId.isBlank()) {
            return readSnapshot(sessionId, safeChangeSetId(changeSetId));
        }
        for (Map<String, Object> entry : readIndex(sessionId)) {
            if (integer(entry.get("turn_index")) == (turnIndex == null ? -1 : turnIndex)) {
                return readSnapshot(sessionId, text(entry.get("change_set_id")));
            }
        }
        return Map.of();
    }

    private void updateIndexStatus(String sessionId, String changeSetId, String status) {
        List<Map<String, Object>> index = readIndex(sessionId);
        index.stream().filter(entry -> changeSetId.equals(text(entry.get("change_set_id"))))
                .forEach(entry -> entry.put("status", status));
        writeAtomic(indexPath(sessionId), index);
    }

    private static Map<String, Object> diffPayload(String kind, Map<String, Change> changes,
            boolean includeFiles, boolean includeHunks) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("kind", kind);
        payload.put("is_dirty", !changes.isEmpty());
        payload.putAll(diffPayloadFields(changes, includeFiles, includeHunks));
        return payload;
    }

    private static Map<String, Object> diffPayloadFields(Map<String, Change> changes,
            boolean includeFiles, boolean includeHunks) {
        Map<String, Object> files = new LinkedHashMap<>();
        int added = 0;
        int removed = 0;
        for (Change change : changes.values()) {
            Map<String, Object> file = filePayload(change, includeHunks);
            added += integer(file.get("lines_added"));
            removed += integer(file.get("lines_removed"));
            if (includeFiles) {
                files.put(change.path(), file);
            }
        }
        return Map.of("stats", Map.of("files_changed", changes.size(), "lines_added", added,
                "lines_removed", removed), "files", files);
    }

    private static Map<String, Object> filePayload(Change change, boolean includeHunks) {
        FileState before = change.before();
        FileState after = change.after();
        boolean binary = before.binary() || after.binary();
        List<String> beforeLines = before.textLines();
        List<String> afterLines = after.textLines();
        String status = !before.present() ? "added" : !after.present() ? "deleted" : "modified";
        int removed = binary ? 0 : beforeLines.size();
        int added = binary ? 0 : afterLines.size();
        List<Map<String, Object>> hunks = new ArrayList<>();
        if (includeHunks && !binary && (!beforeLines.isEmpty() || !afterLines.isEmpty())) {
            List<String> lines = new ArrayList<>();
            beforeLines.stream().limit(MAX_HUNK_LINES).forEach(line -> lines.add("-" + line));
            afterLines.stream().limit(Math.max(0, MAX_HUNK_LINES - lines.size()))
                    .forEach(line -> lines.add("+" + line));
            hunks.add(Map.of("old_start", 1, "old_lines", beforeLines.size(), "new_start", 1,
                    "new_lines", afterLines.size(), "lines", lines));
        }
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("file_path", change.path());
        file.put("status", status);
        file.put("change_type", status);
        file.put("lines_added", added);
        file.put("lines_removed", removed);
        file.put("is_binary", binary);
        file.put("is_new_file", !before.present());
        file.put("is_deleted_file", !after.present());
        file.put("is_untracked", !before.present());
        file.put("is_large_file", before.truncated() || after.truncated());
        file.put("is_truncated", before.truncated() || after.truncated()
                || beforeLines.size() + afterLines.size() > MAX_HUNK_LINES);
        file.put("hunks", hunks);
        return file;
    }

    private static Map<String, Object> publicTurn(Map<String, Object> snapshot,
            boolean includeFiles, boolean includeHunks) {
        if (snapshot == null || snapshot.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>(snapshot);
        result.remove("changes");
        result.remove("file_operations");
        Map<String, Change> changes = deserializeChanges(snapshot.get("changes"));
        result.putAll(diffPayloadFields(changes, includeFiles, includeHunks));
        return result;
    }

    private static Map<String, Object> repoPayload(ProjectGitStatus status) {
        Map<String, Object> repo = new LinkedHashMap<>();
        repo.put("is_git", status.git());
        repo.put("repo_root", emptyToNull(status.repoRoot()));
        repo.put("branch", emptyToNull(status.branch()));
        repo.put("head", emptyToNull(status.head()));
        repo.put("transient", status.transientState());
        return repo;
    }

    private static Map<String, Object> serializeChanges(Map<String, Change> changes) {
        Map<String, Object> result = new LinkedHashMap<>();
        changes.forEach((path, change) -> result.put(path,
                Map.of("path", path, "before", change.before().toMap(), "after", change.after().toMap())));
        return result;
    }

    private static Map<String, Change> deserializeChanges(Object raw) {
        if (!(raw instanceof Map<?, ?> values)) {
            return Map.of();
        }
        Map<String, Change> changes = new LinkedHashMap<>();
        values.forEach((key, value) -> {
            if (value instanceof Map<?, ?> change) {
                String path = String.valueOf(key);
                changes.put(path, new Change(path, FileState.from(change.get("before")),
                        FileState.from(change.get("after"))));
            }
        });
        return changes;
    }

    private static List<Map<String, Object>> fileOperations(Map<String, Change> changes) {
        return changes.values().stream().map(change -> {
            String operation = !change.before().present() ? "create"
                    : !change.after().present() ? "delete" : "update";
            return Map.<String, Object>of("path", change.path(), "operation", operation,
                    "before_sha256", change.before().sha256(), "after_sha256", change.after().sha256(),
                    "timestamp", now());
        }).toList();
    }

    private static FileState headState(Path root, String head, String path) {
        if (head == null || head.isBlank()) {
            return FileState.missing();
        }
        ProjectGitService.CommandResult result = ProjectGitService.run(root, COMMAND_TIMEOUT,
                "show", head + ":" + path);
        if (result.exitCode() != 0) {
            return FileState.missing();
        }
        return FileState.of(result.output().getBytes(StandardCharsets.UTF_8), false);
    }

    private static FileState readState(Path root, String relativePath) {
        try {
            Path target = safeTarget(root, relativePath);
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                return FileState.missing();
            }
            if (Files.isSymbolicLink(target) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                return FileState.missing();
            }
            long size = Files.size(target);
            if (size > MAX_FILE_BYTES) {
                return FileState.truncated(size, digestFile(target));
            }
            return FileState.of(Files.readAllBytes(target), false);
        } catch (IOException | IllegalArgumentException error) {
            return FileState.missing();
        }
    }

    private static void writeState(Path root, String relativePath, FileState state) throws IOException {
        Path target = safeTarget(root, relativePath);
        if (!state.present()) {
            if (Files.isSymbolicLink(target)) {
                throw new IllegalArgumentException("symbolic-link targets cannot be restored");
            }
            Files.deleteIfExists(target);
            return;
        }
        if (state.truncated()) {
            throw new IllegalArgumentException("large files cannot be restored from a truncated snapshot");
        }
        Files.createDirectories(target.getParent());
        verifyAncestors(root, target.getParent());
        if (Files.isSymbolicLink(target)) {
            throw new IllegalArgumentException("symbolic-link targets cannot be restored");
        }
        Path temporary = Files.createTempFile(target.getParent(), ".jiuwenswarm-restore-", ".tmp");
        try {
            Files.write(temporary, state.bytes(), StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Set<String> changedPaths(Path root) {
        ProjectGitService.CommandResult result = ProjectGitService.run(root, COMMAND_TIMEOUT,
                "status", "--porcelain=v1", "-z", "--untracked-files=all");
        if (result.exitCode() != 0) {
            throw new ProjectGitException("GIT_DIFF_FAILED", "Git working-tree changes could not be read");
        }
        Set<String> paths = new LinkedHashSet<>();
        String[] entries = result.output().split("\u0000", -1);
        for (int index = 0; index < entries.length; index++) {
            String entry = entries[index];
            if (entry.length() < 4) {
                continue;
            }
            String code = entry.substring(0, 2);
            String path = entry.substring(3);
            addSafeRelativePath(paths, path);
            if ((code.indexOf('R') >= 0 || code.indexOf('C') >= 0) && index + 1 < entries.length) {
                addSafeRelativePath(paths, entries[++index]);
            }
        }
        return paths;
    }

    private static void addSafeRelativePath(Set<String> result, String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        Path path = Path.of(raw).normalize();
        if (!path.isAbsolute() && !path.startsWith("..")) {
            result.add(path.toString().replace(path.getFileSystem().getSeparator(), "/"));
        }
    }

    private static List<String> limited(Set<String> paths) {
        return paths.stream().sorted().limit(MAX_FILES).toList();
    }

    private static Path repositoryRoot(ProjectMetadata project) {
        ProjectGitStatus status = new ProjectGitInspector().inspect(project);
        if (!status.git()) {
            throw new ProjectGitException("GIT_NOT_INITIALIZED", "project is not a Git repository");
        }
        return canonicalRoot(status.repoRoot());
    }

    private static Path canonicalRoot(String value) {
        try {
            Path root = Path.of(value).toAbsolutePath().normalize();
            if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                throw new ProjectGitException("PROJECT_DIR_MISSING", "repository root is unavailable");
            }
            return root.toRealPath();
        } catch (IOException | RuntimeException error) {
            if (error instanceof ProjectGitException gitError) {
                throw gitError;
            }
            throw new ProjectGitException("PROJECT_DIR_MISSING", "repository root cannot be resolved");
        }
    }

    private static Path safeTarget(Path root, String raw) {
        Path relative = Path.of(raw == null ? "" : raw);
        if (relative.isAbsolute()) {
            throw new IllegalArgumentException("file path must be relative");
        }
        Path target = root.resolve(relative).normalize();
        if (!target.startsWith(root)) {
            throw new IllegalArgumentException("file path escapes repository root");
        }
        return target;
    }

    private static void verifyAncestors(Path root, Path start) throws IOException {
        Path cursor = start;
        while (cursor != null && cursor.startsWith(root)) {
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                if (!cursor.toRealPath().startsWith(root)) {
                    throw new IllegalArgumentException("file path escapes through a symbolic link");
                }
                return;
            }
            cursor = cursor.getParent();
        }
        throw new IllegalArgumentException("file path escapes repository root");
    }

    private List<Map<String, Object>> readIndex(String sessionId) {
        Path path = indexPath(sessionId);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return new ArrayList<>();
        }
        try {
            return new ArrayList<>(Json.parseList(Files.readString(path)));
        } catch (IOException | RuntimeException error) {
            throw new ProjectGitException("DIFF_STORE_FAILED", "turn diff index could not be read");
        }
    }

    private Map<String, Object> readSnapshot(String sessionId, String changeSetId) {
        Path path = snapshotPath(sessionId, changeSetId);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return Map.of();
        }
        try {
            return new LinkedHashMap<>(Json.parseMap(Files.readString(path)));
        } catch (IOException | RuntimeException error) {
            throw new ProjectGitException("DIFF_STORE_FAILED", "turn diff snapshot could not be read");
        }
    }

    private void writeAtomic(Path target, Object value) {
        try {
            Files.createDirectories(target.getParent());
            verifyStorePath(target.getParent());
            Path temporary = Files.createTempFile(target.getParent(), ".jiuwenswarm-diff-", ".tmp");
            try {
                Files.writeString(temporary, Json.stringify(value), StandardOpenOption.TRUNCATE_EXISTING);
                try {
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException | RuntimeException error) {
            throw new ProjectGitException("DIFF_STORE_FAILED", "turn diff snapshot could not be saved");
        }
    }

    private void verifyStorePath(Path path) throws IOException {
        Path real = path.toRealPath();
        if (!real.startsWith(sessionsRoot) || Files.isSymbolicLink(path)) {
            throw new ProjectGitException("DIFF_STORE_FAILED", "turn diff path escapes the session store");
        }
    }

    private Path indexPath(String sessionId) {
        return sessionDirectory(sessionId).resolve("code-turns").resolve("index.json");
    }

    private Path snapshotPath(String sessionId, String changeSetId) {
        return sessionDirectory(sessionId).resolve("code-turns").resolve(safeChangeSetId(changeSetId) + ".json");
    }

    private Path sessionDirectory(String sessionId) {
        FileSessionStore.validateSessionId(sessionId);
        Path directory = sessionsRoot.resolve(sessionId).normalize();
        if (!directory.startsWith(sessionsRoot) || Files.isSymbolicLink(directory)) {
            throw new ProjectGitException("DIFF_STORE_FAILED", "invalid session diff directory");
        }
        return directory;
    }

    private static String safeChangeSetId(String value) {
        try {
            return UUID.fromString(value).toString();
        } catch (IllegalArgumentException error) {
            throw new ProjectGitException("BAD_REQUEST", "change_set_id is invalid");
        }
    }

    private <T> T withSessionLock(String sessionId, java.util.function.Supplier<T> operation) {
        Path key = sessionDirectory(sessionId);
        ReentrantLock lock = LOCKS.computeIfAbsent(key, ignored -> new ReentrantLock());
        lock.lock();
        try {
            Path lockPath = locksRoot.resolve("session-" + sessionId + ".lock").normalize();
            if (!lockPath.startsWith(locksRoot) || Files.isSymbolicLink(lockPath)) {
                throw new ProjectGitException("DIFF_STORE_FAILED", "invalid turn diff lock path");
            }
            try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE); FileLock ignored = channel.lock()) {
                return operation.get();
            } catch (IOException error) {
                throw new ProjectGitException("DIFF_STORE_FAILED", "turn diff store could not be locked");
            }
        } finally {
            lock.unlock();
        }
    }

    private static String digestFile(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(path)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) >= 0) {
                    if (count > 0) {
                        digest.update(buffer, 0, count);
                    }
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    private static String gitOptional(Path root, String... arguments) {
        ProjectGitService.CommandResult result = ProjectGitService.run(root, COMMAND_TIMEOUT, arguments);
        return result.exitCode() == 0 ? result.output() : "";
    }

    private static String preview(String value) {
        String text = value(value, "").replaceAll("\\s+", " ").strip();
        return text.length() <= 200 ? text : text.substring(0, 200);
    }

    private static String value(String candidate, String fallback) {
        return candidate == null || candidate.isBlank() ? fallback : candidate.strip();
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static int integer(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(text(value));
        } catch (NumberFormatException error) {
            return 0;
        }
    }

    private static Object emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static double now() {
        return Instant.now().toEpochMilli() / 1000.0D;
    }

    private static String digest(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes, 0, 8);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    /** In-memory request boundary passed from chat start to terminal completion. */
    public record TurnCapture(String sessionId, String projectId, Path repoRoot, String requestId,
            String userMessageId, String promptPreview, String baseHead, String branch,
            Map<String, FileState> before, Set<String> dirtyPaths, Instant startedAt) {
        /** Make captured collections immutable. */
        public TurnCapture {
            before = Collections.unmodifiableMap(new LinkedHashMap<>(before));
            dirtyPaths = Collections.unmodifiableSet(new LinkedHashSet<>(dirtyPaths));
        }
    }

    private record Change(String path, FileState before, FileState after) { }

    /** Bounded file state stored for safe discard and redo. */
    public record FileState(boolean present, boolean binary, boolean truncated, long size,
            String sha256, String content) {
        private static FileState missing() {
            return new FileState(false, false, false, 0, "", "");
        }

        private static FileState truncated(long size, String sha256) {
            return new FileState(true, true, true, size, sha256, "");
        }

        private static FileState of(byte[] bytes, boolean truncated) {
            boolean binary = false;
            for (byte value : bytes) {
                if (value == 0) {
                    binary = true;
                    break;
                }
            }
            return new FileState(true, binary, truncated, bytes.length, digestBytes(bytes),
                    Base64.getEncoder().encodeToString(bytes));
        }

        private static FileState from(Object raw) {
            if (!(raw instanceof Map<?, ?> value)) {
                return missing();
            }
            return new FileState(Boolean.TRUE.equals(value.get("present")), Boolean.TRUE.equals(value.get("binary")),
                    Boolean.TRUE.equals(value.get("truncated")), longValue(value.get("size")),
                    text(value.get("sha256")), text(value.get("content")));
        }

        private Map<String, Object> toMap() {
            return Map.of("present", present, "binary", binary, "truncated", truncated, "size", size,
                    "sha256", sha256, "content", content);
        }

        private byte[] bytes() {
            return content.isEmpty() ? new byte[0] : Base64.getDecoder().decode(content);
        }

        private List<String> textLines() {
            if (!present || binary || truncated) {
                return List.of();
            }
            return new String(bytes(), StandardCharsets.UTF_8).lines().toList();
        }

        private boolean sameContent(FileState other) {
            if (present != other.present) {
                return false;
            }
            if (!present) {
                return true;
            }
            if (truncated || other.truncated) {
                return size == other.size && sha256.equals(other.sha256);
            }
            return sha256.equals(other.sha256);
        }

        private static long longValue(Object value) {
            return value instanceof Number number ? number.longValue() : 0L;
        }

        private static String digestBytes(byte[] bytes) {
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            } catch (NoSuchAlgorithmException error) {
                throw new IllegalStateException("SHA-256 is unavailable", error);
            }
        }
    }
}

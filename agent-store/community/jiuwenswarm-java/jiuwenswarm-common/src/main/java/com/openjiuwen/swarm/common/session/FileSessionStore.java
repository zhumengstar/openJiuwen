/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.session;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.SwarmException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * File-backed {@link SessionStore} compatible with the Python 0.2.5 layout.
 *
 * <p>Metadata replacement is atomic and all per-session operations use OS file locks so a separate Gateway process
 * can safely read while the AgentServer appends history.
 */
public final class FileSessionStore implements SessionStore {
    private static final Pattern SESSION_ID = Pattern.compile(
            "^[A-Za-z0-9_](?:[A-Za-z0-9_.-]{0,78}[A-Za-z0-9_])?$");
    private static final int MAX_CREATE_TOKEN_LENGTH = 512;
    private static final String METADATA_FILE = "metadata.json";
    private static final String HISTORY_FILE = "history.jsonl";
    private static final String CONTEXT_USAGE_FILE = "context-usage.json";
    private static final Map<Path, ReentrantLock> JVM_LOCKS = new ConcurrentHashMap<>();

    private final Path root;
    private final Path locksRoot;
    private final Path tokenRoot;

    /** Use the standard JiuwenSwarm session directory. */
    public FileSessionStore() {
        this(Paths.getAgentSessionsDir());
    }

    /** Use an explicit root, primarily for tests and embedded runtimes. */
    public FileSessionStore(Path sessionsRoot) {
        try {
            Path normalized = sessionsRoot.toAbsolutePath().normalize();
            Files.createDirectories(normalized);
            // The configured root is trusted, so resolve it once to tolerate
            // platform-managed links such as /var -> /private/var on macOS.
            // Every path created below this canonical root is still checked.
            this.root = normalized.toRealPath();
            this.locksRoot = root.resolve(".locks");
            this.tokenRoot = root.resolve(".create-tokens");
            Files.createDirectories(locksRoot);
            Files.createDirectories(tokenRoot);
            rejectSymbolicLinkChain(locksRoot);
            rejectSymbolicLinkChain(tokenRoot);
        } catch (IOException e) {
            throw new SwarmException("Failed to initialize session store", e);
        }
    }

    @Override
    public SessionCreateResult create(SessionCreateRequest request) {
        validateCreateRequest(request);
        String tokenHash = sha256(request.createToken());
        return withLock("token-" + tokenHash, () -> {
            Path mapping = tokenRoot.resolve(tokenHash + ".json");
            String sessionId;
            if (Files.isRegularFile(mapping, LinkOption.NOFOLLOW_LINKS)) {
                Map<String, Object> tokenData = readMap(mapping);
                sessionId = String.valueOf(tokenData.getOrDefault("session_id", "")).strip();
                validateSessionId(sessionId);
            } else {
                sessionId = "session-" + UUID.randomUUID();
                writeAtomic(mapping, Map.of("session_id", sessionId));
            }
            String finalSessionId = sessionId;
            boolean created = readMetadata(finalSessionId).isEmpty();
            SessionMetadata metadata = withSessionLock(sessionId, () -> {
                Optional<SessionMetadata> existing = readMetadata(finalSessionId);
                if (existing.isPresent()) {
                    return existing.get();
                }
                Path directory = resolveSessionDirectory(finalSessionId, true);
                SessionMetadata initial = SessionMetadata.create(finalSessionId, request);
                writeAtomic(directory.resolve(METADATA_FILE), initial.toMap());
                return initial;
            });
            return new SessionCreateResult(metadata, created);
        });
    }

    @Override
    public Optional<SessionMetadata> get(String sessionId) {
        validateSessionId(sessionId);
        return withSessionLock(sessionId, () -> readMetadata(sessionId));
    }

    @Override
    public SessionPage list(int requestedLimit, int requestedOffset) {
        int limit = Math.max(1, Math.min(requestedLimit, 200));
        int offset = Math.max(0, requestedOffset);
        List<SessionMetadata> all = listAll();
        int from = Math.min(offset, all.size());
        int to = Math.min(from + limit, all.size());
        return new SessionPage(all.subList(from, to), all.size(), limit, offset);
    }

    @Override
    public List<SessionMetadata> listAll() {
        List<SessionMetadata> all = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (name.startsWith(".") || !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)
                        || Files.isSymbolicLink(entry) || !SESSION_ID.matcher(name).matches()) {
                    continue;
                }
                get(name).ifPresent(all::add);
            }
        } catch (IOException e) {
            throw new SwarmException("Failed to list sessions", e);
        }
        all.sort(Comparator.comparingDouble(SessionMetadata::lastMessageAt).reversed()
                .thenComparing(SessionMetadata::sessionId));
        return List.copyOf(all);
    }

    @Override
    public Optional<SessionMetadata> rename(String sessionId, String title) {
        validateSessionId(sessionId);
        return withSessionLock(sessionId, () -> readMetadata(sessionId).map(metadata -> {
            SessionMetadata updated = metadata.withTitle(title);
            writeAtomic(resolveSessionDirectory(sessionId, false).resolve(METADATA_FILE), updated.toMap());
            return updated;
        }));
    }

    @Override
    public Optional<SessionMetadata> pin(String sessionId, boolean pinned) {
        validateSessionId(sessionId);
        return withLock("session-index", () -> {
            Optional<SessionMetadata> selected = readMetadata(sessionId);
            if (selected.isEmpty()) {
                return Optional.empty();
            }
            List<SessionMetadata> metadata = new ArrayList<>(listAll());
            List<SessionMetadata> pinnedSessions = new ArrayList<>();
            for (SessionMetadata candidate : metadata) {
                if (candidate.sessionId().equals(sessionId)) {
                    if (pinned) {
                        pinnedSessions.add(candidate.withPin(true, candidate.pinned() ? candidate.pinOrder() : 1));
                    }
                } else if (candidate.pinned()) {
                    pinnedSessions.add(candidate);
                }
            }
            pinnedSessions.sort(Comparator
                    .comparingInt((SessionMetadata value) -> value.sessionId().equals(sessionId) && pinned
                            && !selected.get().pinned() ? 0 : value.pinOrder())
                    .thenComparing(SessionMetadata::sessionId));
            SessionMetadata result = selected.get().withPin(false, 0);
            int order = 1;
            for (SessionMetadata candidate : pinnedSessions) {
                SessionMetadata updated = updatePin(candidate.sessionId(), true, order++);
                if (updated.sessionId().equals(sessionId)) {
                    result = updated;
                }
            }
            if (!pinned) {
                result = updatePin(sessionId, false, 0);
            }
            return Optional.of(result);
        });
    }

    @Override
    public Optional<SessionMetadata> bindProject(String sessionId, String projectId, String projectDir,
            String workMode) {
        validateSessionId(sessionId);
        String normalizedProjectId = projectId == null ? "" : projectId.strip();
        String normalizedProjectDir = projectDir == null ? "" : projectDir.strip();
        String normalizedWorkMode = workMode == null ? "" : workMode.strip().toLowerCase();
        if (!Set.of("work", "code", "design").contains(normalizedWorkMode)) {
            throw new IllegalArgumentException("invalid work_mode");
        }
        if (!normalizedProjectDir.isEmpty() && !Path.of(normalizedProjectDir).isAbsolute()) {
            throw new IllegalArgumentException("project_dir must be an absolute path");
        }
        return withSessionLock(sessionId, () -> readMetadata(sessionId).map(metadata -> {
            boolean unchanged = metadata.projectId().equals(normalizedProjectId)
                    && metadata.projectDir().equals(normalizedProjectDir)
                    && metadata.workMode().equals(normalizedWorkMode);
            if (metadata.messageCount() > 0 && !unchanged) {
                throw new IllegalStateException("session project binding is immutable after the first message");
            }
            SessionMetadata updated = metadata.withProject(normalizedProjectId, normalizedProjectDir,
                    normalizedWorkMode);
            writeAtomic(resolveSessionDirectory(sessionId, false).resolve(METADATA_FILE), updated.toMap());
            return updated;
        }));
    }

    @Override
    public Optional<SessionMetadata> bindModel(String sessionId, String model) {
        validateSessionId(sessionId);
        String normalized = model == null ? "" : model.strip();
        if (normalized.isEmpty() || normalized.length() > 512) {
            throw new IllegalArgumentException("model must be a non-empty value of at most 512 characters");
        }
        return withSessionLock(sessionId, () -> readMetadata(sessionId).map(metadata -> {
            if (normalized.equals(metadata.model())) {
                return metadata;
            }
            SessionMetadata updated = metadata.withModel(normalized);
            writeAtomic(resolveSessionDirectory(sessionId, false).resolve(METADATA_FILE), updated.toMap());
            return updated;
        }));
    }

    @Override
    public Optional<SessionMetadata> bindTeam(String sessionId, String teamName) {
        return bindTeam(sessionId, teamName, "");
    }

    @Override
    public Optional<SessionMetadata> bindTeam(String sessionId, String teamName, String teamTemplateId) {
        validateSessionId(sessionId);
        String normalizedTeam = teamName == null ? "" : teamName.strip();
        String normalizedTemplate = teamTemplateId == null ? "" : teamTemplateId.strip();
        if (!normalizedTeam.isEmpty() && (normalizedTeam.equals(".") || normalizedTeam.equals("..")
                || normalizedTeam.contains("/") || normalizedTeam.contains("\\"))) {
            throw new IllegalArgumentException("invalid team_name");
        }
        if (!normalizedTemplate.isEmpty() && (normalizedTemplate.equals(".") || normalizedTemplate.equals("..")
                || normalizedTemplate.contains("/") || normalizedTemplate.contains("\\"))) {
            throw new IllegalArgumentException("invalid team_template_id");
        }
        return withSessionLock(sessionId, () -> readMetadata(sessionId).map(metadata -> {
            if (metadata.processing()) {
                throw new IllegalStateException("cannot rebind a team while the session is processing");
            }
            SessionMetadata updated = metadata.withTeam(normalizedTeam, normalizedTemplate);
            writeAtomic(resolveSessionDirectory(sessionId, false).resolve(METADATA_FILE), updated.toMap());
            return updated;
        }));
    }

    @Override
    public boolean delete(String sessionId) {
        validateSessionId(sessionId);
        return withSessionLock(sessionId, () -> {
            Path directory = resolveSessionDirectory(sessionId, false);
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            rejectSymbolicLink(directory);
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            } catch (IOException e) {
                throw new SwarmException("Failed to delete session", e);
            }
            return true;
        });
    }

    @Override
    public SessionCreateResult fork(String sourceSessionId, String throughRecordId, SessionCreateRequest request) {
        validateSessionId(sourceSessionId);
        List<HistoryRecord> source = withSessionLock(sourceSessionId, () -> {
            if (readMetadata(sourceSessionId).isEmpty()) {
                throw new IllegalArgumentException("session not found: " + sourceSessionId);
            }
            return readHistory(sourceSessionId);
        });
        int end = source.size();
        String boundary = throughRecordId == null ? "" : throughRecordId.strip();
        if (!boundary.isEmpty()) {
            end = -1;
            for (int index = 0; index < source.size(); index++) {
                if (boundary.equals(source.get(index).id())) {
                    end = index + 1;
                    break;
                }
            }
            if (end < 0) {
                throw new IllegalArgumentException("history record not found: " + boundary);
            }
        }
        SessionCreateResult result = create(request);
        try {
            if (result.created()) {
                for (HistoryRecord record : source.subList(0, end)) {
                    appendHistory(result.metadata().sessionId(), record);
                }
            }
        } catch (SwarmException | IllegalArgumentException error) {
            if (result.created()) {
                delete(result.metadata().sessionId());
            }
            throw error;
        }
        return new SessionCreateResult(get(result.metadata().sessionId()).orElseThrow(), result.created());
    }

    @Override
    public int rewind(String sessionId, int turns) {
        validateSessionId(sessionId);
        if (turns <= 0) {
            throw new IllegalArgumentException("turns must be positive");
        }
        return withSessionLock(sessionId, () -> {
            SessionMetadata metadata = readMetadata(sessionId)
                    .orElseThrow(() -> new IllegalArgumentException("session not found: " + sessionId));
            List<HistoryRecord> records = readHistory(sessionId);
            int remainingTurns = turns;
            int cut = records.size();
            for (int index = records.size() - 1; index >= 0; index--) {
                if ("user".equals(records.get(index).role()) && --remainingTurns == 0) {
                    cut = index;
                    break;
                }
            }
            if (remainingTurns > 0) {
                cut = 0;
            }
            List<HistoryRecord> retained = List.copyOf(records.subList(0, cut));
            writeHistoryAtomic(resolveSessionDirectory(sessionId, false).resolve(HISTORY_FILE), retained);
            writeAtomic(resolveSessionDirectory(sessionId, false).resolve(METADATA_FILE),
                    metadata.withHistory(retained).toMap());
            deleteContextUsage(resolveSessionDirectory(sessionId, false).resolve(CONTEXT_USAGE_FILE));
            return retained.size();
        });
    }

    @Override
    public void markProcessing(String sessionId, boolean processing) {
        validateSessionId(sessionId);
        withSessionLock(sessionId, () -> {
            SessionMetadata metadata = readMetadata(sessionId)
                    .orElseThrow(() -> new IllegalArgumentException("session not found: " + sessionId));
            writeAtomic(resolveSessionDirectory(sessionId, false).resolve(METADATA_FILE),
                    metadata.withProcessing(processing).toMap());
            return null;
        });
    }

    @Override
    public void appendHistory(String sessionId, HistoryRecord record) {
        validateSessionId(sessionId);
        withSessionLock(sessionId, () -> {
            SessionMetadata metadata = readMetadata(sessionId)
                    .orElseThrow(() -> new IllegalArgumentException("session not found: " + sessionId));
            Path directory = resolveSessionDirectory(sessionId, false);
            Path history = directory.resolve(HISTORY_FILE);
            String line = Json.stringify(record.toMap()) + "\n";
            try (FileChannel channel = FileChannel.open(history, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                channel.write(ByteBuffer.wrap(line.getBytes(StandardCharsets.UTF_8)));
                channel.force(true);
            } catch (IOException e) {
                throw new SwarmException("Failed to append session history", e);
            }
            writeAtomic(directory.resolve(METADATA_FILE), metadata.afterHistoryRecord(record).toMap());
            return null;
        });
    }

    @Override
    public HistoryPage historyPage(String sessionId, int pageIndex, int pageSize) {
        validateSessionId(sessionId);
        if (pageIndex <= 0) {
            throw new IllegalArgumentException("page_idx must be positive");
        }
        int size = Math.max(1, Math.min(pageSize, 200));
        return withSessionLock(sessionId, () -> {
            List<HistoryRecord> all = readHistory(sessionId);
            int totalPages = Math.max(1, (all.size() + size - 1) / size);
            if (pageIndex > totalPages) {
                throw new IllegalArgumentException("invalid page_idx or session history not found");
            }
            List<HistoryRecord> reversed = new ArrayList<>(all);
            Collections.reverse(reversed);
            int from = (pageIndex - 1) * size;
            int to = Math.min(from + size, reversed.size());
            return new HistoryPage(sessionId, pageIndex, totalPages, reversed.subList(from, to));
        });
    }

    @Override
    public List<HistoryRecord> recentHistory(String sessionId, int requestedLimit) {
        validateSessionId(sessionId);
        int limit = Math.max(1, Math.min(requestedLimit, 200));
        return withSessionLock(sessionId, () -> {
            List<HistoryRecord> all = readHistory(sessionId);
            int from = Math.max(0, all.size() - limit);
            return List.copyOf(all.subList(from, all.size()));
        });
    }

    @Override
    public List<HistoryRecord> listHistory(String sessionId) {
        validateSessionId(sessionId);
        return withSessionLock(sessionId, () -> List.copyOf(readHistory(sessionId)));
    }

    @Override
    public Optional<SessionContextUsage> getContextUsage(String sessionId) {
        validateSessionId(sessionId);
        return withSessionLock(sessionId, () -> {
            if (readMetadata(sessionId).isEmpty()) {
                return Optional.empty();
            }
            Path usage = resolveSessionDirectory(sessionId, false).resolve(CONTEXT_USAGE_FILE);
            if (!Files.isRegularFile(usage, LinkOption.NOFOLLOW_LINKS)) {
                return Optional.empty();
            }
            return Optional.of(SessionContextUsage.fromMap(readMap(usage)));
        });
    }

    @Override
    public void saveContextUsage(String sessionId, SessionContextUsage usage) {
        validateSessionId(sessionId);
        if (usage == null) {
            throw new IllegalArgumentException("context usage is required");
        }
        withSessionLock(sessionId, () -> {
            if (readMetadata(sessionId).isEmpty()) {
                throw new IllegalArgumentException("session not found: " + sessionId);
            }
            writeAtomic(resolveSessionDirectory(sessionId, false).resolve(CONTEXT_USAGE_FILE), usage.toMap());
            return null;
        });
    }

    private List<HistoryRecord> readHistory(String sessionId) {
        Path directory = resolveSessionDirectory(sessionId, false);
        Path history = directory.resolve(HISTORY_FILE);
        if (!Files.isRegularFile(history, LinkOption.NOFOLLOW_LINKS)) {
            return new ArrayList<>();
        }
        rejectSymbolicLink(history);
        try {
            List<HistoryRecord> records = new ArrayList<>();
            for (String line : Files.readAllLines(history, StandardCharsets.UTF_8)) {
                if (!line.isBlank()) {
                    records.add(HistoryRecord.fromMap(Json.parseMap(line)));
                }
            }
            return records;
        } catch (IOException e) {
            throw new SwarmException("Failed to read session history", e);
        }
    }

    private Optional<SessionMetadata> readMetadata(String sessionId) {
        Path directory = resolveSessionDirectory(sessionId, false);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        Path metadata = directory.resolve(METADATA_FILE);
        if (!Files.isRegularFile(metadata, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        return Optional.of(SessionMetadata.fromMap(readMap(metadata)));
    }

    private SessionMetadata updatePin(String sessionId, boolean pinned, int order) {
        return withSessionLock(sessionId, () -> {
            SessionMetadata current = readMetadata(sessionId)
                    .orElseThrow(() -> new IllegalArgumentException("session not found: " + sessionId));
            SessionMetadata updated = current.withPin(pinned, order);
            writeAtomic(resolveSessionDirectory(sessionId, false).resolve(METADATA_FILE), updated.toMap());
            return updated;
        });
    }

    private Path resolveSessionDirectory(String sessionId, boolean create) {
        validateSessionId(sessionId);
        Path candidate = root.resolve(sessionId).normalize();
        if (!candidate.startsWith(root)) {
            throw new IllegalArgumentException("session path escapes session root");
        }
        rejectSymbolicLinkChain(candidate);
        if (create) {
            try {
                Files.createDirectories(candidate);
            } catch (IOException e) {
                throw new SwarmException("Failed to create session directory", e);
            }
            rejectSymbolicLinkChain(candidate);
        }
        return candidate;
    }

    private <T> T withSessionLock(String sessionId, Supplier<T> action) {
        return withLock("session-" + sessionId, action);
    }

    private <T> T withLock(String key, Supplier<T> action) {
        Path lockPath = locksRoot.resolve(key + ".lock").normalize();
        if (!lockPath.startsWith(locksRoot)) {
            throw new IllegalArgumentException("invalid lock key");
        }
        rejectSymbolicLinkChain(lockPath);
        ReentrantLock processLock = JVM_LOCKS.computeIfAbsent(lockPath, ignored -> new ReentrantLock());
        processLock.lock();
        try {
            try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock ignored = channel.lock()) {
                return action.get();
            } catch (IOException e) {
                throw new SwarmException("Failed to lock session store", e);
            }
        } finally {
            processLock.unlock();
        }
    }

    private static void validateCreateRequest(SessionCreateRequest request) {
        if (request == null || request.createToken().isBlank()) {
            throw new IllegalArgumentException("create_token is required");
        }
        if (request.createToken().length() > MAX_CREATE_TOKEN_LENGTH) {
            throw new IllegalArgumentException("create_token is too long");
        }
        if (!Set.of("agent", "team", "designer").contains(request.mode())
                || !Set.of("work", "code", "design").contains(request.workMode())) {
            throw new UnsupportedOperationException(
                    "MODE_NOT_IMPLEMENTED: only agent/team/designer work/code/design sessions are supported");
        }
    }

    /** Validate a session identifier before it is ever combined with a filesystem path. */
    public static void validateSessionId(String sessionId) {
        if (sessionId == null || !SESSION_ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("invalid session_id");
        }
    }

    private static Map<String, Object> readMap(Path path) {
        rejectSymbolicLink(path);
        try {
            return Json.parseMap(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new SwarmException("Failed to read " + path.getFileName(), e);
        }
    }

    private static void writeAtomic(Path destination, Map<String, Object> value) {
        rejectSymbolicLink(destination);
        try {
            Files.createDirectories(destination.getParent());
            Path temporary = Files.createTempFile(destination.getParent(), ".session-", ".tmp");
            try {
                byte[] bytes = (Json.stringify(new LinkedHashMap<>(value)) + "\n").getBytes(StandardCharsets.UTF_8);
                try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING)) {
                    channel.write(ByteBuffer.wrap(bytes));
                    channel.force(true);
                }
                moveAtomically(temporary, destination);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            throw new SwarmException("Failed to write " + destination.getFileName(), e);
        }
    }

    private static void writeHistoryAtomic(Path destination, List<HistoryRecord> records) {
        rejectSymbolicLink(destination);
        StringBuilder content = new StringBuilder();
        for (HistoryRecord record : records) {
            content.append(Json.stringify(record.toMap())).append('\n');
        }
        try {
            Files.createDirectories(destination.getParent());
            Path temporary = Files.createTempFile(destination.getParent(), ".history-", ".tmp");
            try {
                try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING)) {
                    channel.write(ByteBuffer.wrap(content.toString().getBytes(StandardCharsets.UTF_8)));
                    channel.force(true);
                }
                moveAtomically(temporary, destination);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            throw new SwarmException("Failed to rewrite session history", e);
        }
    }

    /**
     * Replace the destination with the temporary file, preferring an atomic move
     * but falling back to a plain replace on platforms where the atomic variant
     * is unavailable or transiently denied (Windows can reject ATOMIC_MOVE with
     * AccessDeniedException while another handle is open).
     */
    private static void moveAtomically(Path source, Path destination) throws IOException {
        try {
            Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException | java.nio.file.AccessDeniedException ignored) {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteContextUsage(Path path) {
        rejectSymbolicLink(path);
        try {
            Files.deleteIfExists(path);
        } catch (IOException error) {
            throw new SwarmException("Failed to clear context usage", error);
        }
    }

    private static void rejectSymbolicLink(Path path) {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(path)) {
            throw new IllegalArgumentException("symbolic links are not allowed in the session store");
        }
    }

    /** Reject any symbolic link below the canonical session root. */
    private static void rejectSymbolicLinkChain(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        Path current = absolute.getRoot();
        for (Path segment : absolute) {
            current = current.resolve(segment);
            rejectSymbolicLink(current);
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Transactional local skill catalog used by the AgentServer RPC layer.
 *
 * <p>The catalog accepts either a directory or a ZIP archive, validates the
 * complete tree before publication, and atomically replaces a skill directory.
 * Metadata changes use a sidecar file lock so two server processes cannot lose
 * enablement or revision updates.</p>
 */
public final class SkillCatalog {
    static final long MAX_ARCHIVE_BYTES = 64L * 1024 * 1024;
    static final long MAX_EXPANDED_BYTES = 256L * 1024 * 1024;
    static final int MAX_FILES = 4096;
    static final int MAX_FRONTMATTER_CODE_POINTS = 64 * 1024;

    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final String MANIFEST_FILE = "SKILL.md";
    private static final String METADATA_FILE = "META.json";
    private static final String STATE_FILE = "skills_state.json";
    private static final String STATE_LOCK = ".skills_state.lock";
    private static final String CATALOG_LOCK = ".catalog.lock";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() { };
    private static final ConcurrentMap<Path, ReentrantLock> JVM_LOCKS = new ConcurrentHashMap<>();

    private final Path workspace;
    private final Path skillsRoot;
    private final ReentrantLock mutationLock;
    private volatile Consumer<String> revisionListener = ignored -> { };

    /** Create a catalog rooted at {@code workspace/skills}. */
    public SkillCatalog(Path workspace) {
        this.workspace = Objects.requireNonNull(workspace, "workspace").toAbsolutePath().normalize();
        this.skillsRoot = this.workspace.resolve("skills");
        this.mutationLock = JVM_LOCKS.computeIfAbsent(this.workspace, ignored -> new ReentrantLock());
    }

    /** Notify an owner such as AgentManager when behavior-changing state changes. */
    public void setRevisionListener(Consumer<String> listener) {
        revisionListener = Objects.requireNonNull(listener, "listener");
    }

    /** Return a deterministic immutable snapshot of all valid installed skills. */
    public Snapshot snapshot() {
        try {
            Path root = ensureRoot();
            Map<String, Boolean> enabled = readEnablement();
            List<Entry> entries = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
                for (Path candidate : stream) {
                    String fileName = candidate.getFileName().toString();
                    if (fileName.startsWith(".") || !Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)
                            || Files.isSymbolicLink(candidate)) {
                        continue;
                    }
                    try {
                        Manifest manifest = inspect(candidate);
                        entries.add(toEntry(candidate, manifest, enabled.getOrDefault(manifest.name(), true)));
                    } catch (SkillCatalogException ignored) {
                        // An invalid directory is not executable and is omitted from the catalog.
                    }
                }
            }
            entries.sort(Comparator.comparing(Entry::name));
            return new Snapshot(catalogRevision(), List.copyOf(entries));
        } catch (IOException exception) {
            throw failure("CATALOG_READ_FAILED", "Unable to read the local skill catalog", exception);
        }
    }

    /** Return one immutable catalog entry. */
    public Entry get(String name) {
        String safeName = requireName(name);
        return snapshot().entries().stream().filter(entry -> entry.name().equals(safeName)).findFirst()
                .orElseThrow(() -> new SkillCatalogException("SKILL_NOT_FOUND", "Skill is not installed: " + safeName));
    }

    /** Enable or disable an installed skill and publish a new catalog revision. */
    public Entry setEnabled(String name, boolean enabled) {
        String safeName = requireName(name);
        get(safeName);
        mutateState(state -> {
            Map<String, Object> configs = mapValue(state, "skill_configs");
            configs.put(safeName, Map.of("enabled", enabled));
            state.put("skill_configs", configs);
        });
        revisionListener.accept(catalogRevision());
        return get(safeName);
    }

    /** Install a validated local directory using an atomic publication step. */
    public Entry installDirectory(Path source, boolean replace, Source provenance) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(provenance, "provenance");
        Path absolute = source.toAbsolutePath().normalize();
        if (!Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(absolute)) {
            throw new SkillCatalogException("SOURCE_INVALID", "Skill source must be a regular directory");
        }
        try {
            Path staging = createStagingDirectory();
            try {
                copyTree(absolute, staging);
                return publish(staging, replace, provenance);
            } catch (IOException | SkillCatalogException exception) {
                deleteOwnedTree(staging);
                if (exception instanceof SkillCatalogException catalogException) {
                    throw catalogException;
                }
                throw failure("INSTALL_FAILED", "Unable to stage skill directory", exception);
            }
        } catch (IOException exception) {
            throw failure("INSTALL_FAILED", "Unable to create skill staging directory", exception);
        }
    }

    /** Install a validated ZIP archive using an atomic publication step. */
    public Entry installArchive(Path archive, boolean replace, Source provenance) {
        Objects.requireNonNull(archive, "archive");
        Objects.requireNonNull(provenance, "provenance");
        Path absolute = archive.toAbsolutePath().normalize();
        try {
            if (!Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(absolute)) {
                throw new SkillCatalogException("ARCHIVE_INVALID", "Skill archive must be a regular file");
            }
            if (Files.size(absolute) > MAX_ARCHIVE_BYTES) {
                throw new SkillCatalogException("ARCHIVE_TOO_LARGE", "Skill archive exceeds the size limit");
            }
            Path staging = createStagingDirectory();
            try {
                extractZip(absolute, staging);
                Path root = locateManifestRoot(staging);
                if (!root.equals(staging)) {
                    Path flattened = createStagingDirectory();
                    try {
                        copyTree(root, flattened);
                        deleteOwnedTree(staging);
                        staging = flattened;
                    } catch (IOException | SkillCatalogException exception) {
                        deleteOwnedTree(flattened);
                        throw exception;
                    }
                }
                return publish(staging, replace, provenance);
            } catch (IOException | SkillCatalogException exception) {
                deleteOwnedTree(staging);
                if (exception instanceof SkillCatalogException catalogException) {
                    throw catalogException;
                }
                throw failure("INSTALL_FAILED", "Unable to extract skill archive", exception);
            }
        } catch (IOException exception) {
            throw failure("ARCHIVE_READ_FAILED", "Unable to read skill archive", exception);
        }
    }

    /** Remove one installed skill and its enablement state. */
    public boolean uninstall(String name) {
        String safeName = requireName(name);
        mutationLock.lock();
        try {
            Path root = ensureRoot();
            try (FileChannel channel = FileChannel.open(root.resolve(CATALOG_LOCK),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock ignored = channel.lock()) {
                Path target = safeChild(root, safeName);
                if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    return false;
                }
                if (Files.isSymbolicLink(target)) {
                    throw new SkillCatalogException("PATH_UNSAFE", "Refusing to remove a symbolic-link skill");
                }
                Path trash = safeChild(root, ".trash-" + UUID.randomUUID());
                move(target, trash);
                deleteOwnedTree(trash);
                mutateState(state -> {
                    Map<String, Object> configs = mapValue(state, "skill_configs");
                    configs.remove(safeName);
                    state.put("skill_configs", configs);
                });
                revisionListener.accept(catalogRevision());
                return true;
            }
        } catch (IOException exception) {
            throw failure("UNINSTALL_FAILED", "Unable to uninstall skill: " + safeName, exception);
        } finally {
            mutationLock.unlock();
        }
    }

    public Path skillsRoot() {
        return skillsRoot;
    }

    public String catalogRevision() {
        try {
            Path stateFile = ensureRoot().resolve(STATE_FILE);
            if (!Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) {
                return "0";
            }
            Map<String, Object> state = MAPPER.readValue(stateFile.toFile(), MAP_TYPE);
            return String.valueOf(state.getOrDefault("catalog_revision", 0));
        } catch (IOException exception) {
            throw failure("STATE_READ_FAILED", "Unable to read skill catalog state", exception);
        }
    }

    private Entry publish(Path staging, boolean replace, Source provenance) throws IOException {
        mutationLock.lock();
        try {
            Path root = ensureRoot();
            try (FileChannel channel = FileChannel.open(root.resolve(CATALOG_LOCK),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock ignored = channel.lock()) {
                return publishLocked(staging, replace, provenance, root);
            }
        } finally {
            mutationLock.unlock();
        }
    }

    private Entry publishLocked(Path staging, boolean replace, Source provenance, Path root) throws IOException {
        Manifest manifest = inspect(staging);
        Path target = safeChild(root, manifest.name());
        Path backup = null;
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (!replace) {
                throw new SkillCatalogException("SKILL_EXISTS", "Skill is already installed: " + manifest.name());
            }
            if (Files.isSymbolicLink(target)) {
                throw new SkillCatalogException("PATH_UNSAFE", "Installed skill path is a symbolic link");
            }
            backup = safeChild(root, ".backup-" + UUID.randomUUID());
            move(target, backup);
        }
        try {
            writeMetadata(staging, manifest, provenance);
            move(staging, target);
            if (backup != null) {
                deleteOwnedTree(backup);
            }
        } catch (IOException | SkillCatalogException exception) {
            if (backup != null && Files.exists(backup, LinkOption.NOFOLLOW_LINKS)
                    && !Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                move(backup, target);
            }
            throw exception;
        }
        publishRevision();
        return get(manifest.name());
    }

    private Manifest inspect(Path directory) {
        try {
            Path realDirectory = directory.toRealPath(LinkOption.NOFOLLOW_LINKS);
            Path manifestFile = realDirectory.resolve(MANIFEST_FILE);
            if (!Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(manifestFile)) {
                throw new SkillCatalogException("MANIFEST_MISSING", "Skill directory must contain SKILL.md");
            }
            validateTree(realDirectory);
            String document = Files.readString(manifestFile, StandardCharsets.UTF_8);
            int open = firstNonWhitespace(document);
            if (open < 0 || !document.startsWith("---", open)) {
                throw new SkillCatalogException("MANIFEST_INVALID", "SKILL.md must start with YAML frontmatter");
            }
            int contentStart = document.indexOf('\n', open + 3);
            int close = contentStart < 0 ? -1 : document.indexOf("\n---", contentStart);
            if (close < 0 || close - contentStart > MAX_FRONTMATTER_CODE_POINTS) {
                throw new SkillCatalogException("MANIFEST_INVALID", "SKILL.md frontmatter is missing or too large");
            }
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            options.setMaxAliasesForCollections(20);
            options.setNestingDepthLimit(20);
            options.setCodePointLimit(MAX_FRONTMATTER_CODE_POINTS);
            Object parsed = new Yaml(new SafeConstructor(options)).load(document.substring(contentStart + 1, close));
            if (!(parsed instanceof Map<?, ?> fields)) {
                throw new SkillCatalogException("MANIFEST_INVALID", "SKILL.md frontmatter must be an object");
            }
            String name = requireName(text(fields.get("name")));
            String description = text(fields.get("description"));
            if (description.isBlank()) {
                throw new SkillCatalogException("MANIFEST_INVALID", "SKILL.md description is required");
            }
            String version = text(fields.get("version"));
            if (version.isBlank()) {
                version = "0.0.0";
            }
            List<String> dependencies = stringList(fields.get("dependencies"));
            List<String> platforms = stringList(fields.get("platforms"));
            if (platforms.isEmpty()) {
                platforms = List.of("linux-x86_64");
            }
            Map<String, Object> execution = mapCopy(fields.get("execution"));
            return new Manifest(name, description, version, dependencies, platforms, execution);
        } catch (IOException exception) {
            throw failure("MANIFEST_READ_FAILED", "Unable to inspect skill manifest", exception);
        }
    }

    private Entry toEntry(Path directory, Manifest manifest, boolean enabled) throws IOException {
        Map<String, Object> metadata = readObject(directory.resolve(METADATA_FILE));
        String source = text(metadata.get("source"));
        String origin = text(metadata.get("origin"));
        String checksum = text(metadata.get("checksum_sha256"));
        String trust = text(metadata.get("trust"));
        String revision = digestTree(directory);
        return new Entry(manifest.name(), manifest.description(), manifest.version(),
                source.isBlank() ? "local" : source, origin, checksum, enabled,
                trust.isBlank() ? "local" : trust, revision, manifest.dependencies(),
                manifest.platforms(), manifest.execution());
    }

    private void validateTree(Path root) throws IOException {
        long bytes = 0;
        int files = 0;
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.toList()) {
                if (Files.isSymbolicLink(path)) {
                    throw new SkillCatalogException("SYMLINK_REJECTED", "Skill trees cannot contain symbolic links");
                }
                Path normalized = path.toAbsolutePath().normalize();
                if (!normalized.startsWith(root)) {
                    throw new SkillCatalogException("PATH_UNSAFE", "Skill path escapes the staging directory");
                }
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    files++;
                    bytes += Files.size(path);
                    if (files > MAX_FILES || bytes > MAX_EXPANDED_BYTES) {
                        throw new SkillCatalogException("TREE_TOO_LARGE", "Skill tree exceeds extraction limits");
                    }
                }
            }
        }
    }

    private void extractZip(Path archive, Path target) throws IOException {
        Set<Path> seen = new LinkedHashSet<>();
        long expanded = 0;
        int files = 0;
        try (InputStream input = Files.newInputStream(archive); ZipInputStream zip = new ZipInputStream(input)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String rawName = entry.getName().replace('\\', '/');
                if (rawName.startsWith("/") || rawName.matches("^[A-Za-z]:.*")) {
                    throw new SkillCatalogException("ARCHIVE_PATH_UNSAFE", "Archive contains an absolute path");
                }
                Path output = target.resolve(rawName).normalize();
                if (!output.startsWith(target) || !seen.add(output)) {
                    throw new SkillCatalogException("ARCHIVE_PATH_UNSAFE", "Archive contains an unsafe or duplicate path");
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(output);
                    continue;
                }
                files++;
                if (files > MAX_FILES) {
                    throw new SkillCatalogException("ARCHIVE_TOO_LARGE", "Archive contains too many files");
                }
                Files.createDirectories(output.getParent());
                try (var file = Files.newOutputStream(output, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = zip.read(buffer)) >= 0) {
                        expanded += read;
                        if (expanded > MAX_EXPANDED_BYTES) {
                            throw new SkillCatalogException("ARCHIVE_TOO_LARGE", "Expanded archive exceeds the size limit");
                        }
                        file.write(buffer, 0, read);
                    }
                }
            }
        }
    }

    private Path locateManifestRoot(Path staging) throws IOException {
        if (Files.isRegularFile(staging.resolve(MANIFEST_FILE), LinkOption.NOFOLLOW_LINKS)) {
            return staging;
        }
        try (Stream<Path> children = Files.list(staging)) {
            List<Path> candidates = children.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> Files.isRegularFile(path.resolve(MANIFEST_FILE), LinkOption.NOFOLLOW_LINKS))
                    .toList();
            if (candidates.size() != 1) {
                throw new SkillCatalogException("MANIFEST_MISSING", "Archive must contain exactly one skill root");
            }
            return candidates.getFirst();
        }
    }

    private void copyTree(Path source, Path target) throws IOException {
        Path realSource = source.toRealPath(LinkOption.NOFOLLOW_LINKS);
        try (Stream<Path> paths = Files.walk(realSource)) {
            for (Path path : paths.toList()) {
                if (Files.isSymbolicLink(path)) {
                    throw new SkillCatalogException("SYMLINK_REJECTED", "Skill trees cannot contain symbolic links");
                }
                Path relative = realSource.relativize(path);
                Path output = target.resolve(relative).normalize();
                if (!output.startsWith(target)) {
                    throw new SkillCatalogException("PATH_UNSAFE", "Skill path escapes the staging directory");
                }
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectories(output);
                } else if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    Files.copy(path, output, StandardCopyOption.COPY_ATTRIBUTES);
                } else {
                    throw new SkillCatalogException("FILE_TYPE_REJECTED", "Skill tree contains an unsupported file type");
                }
            }
        }
        validateTree(target);
    }

    private void writeMetadata(Path directory, Manifest manifest, Source provenance) throws IOException {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("name", manifest.name());
        metadata.put("source", provenance.kind());
        metadata.put("origin", provenance.origin());
        metadata.put("checksum_sha256", provenance.checksumSha256());
        metadata.put("trust", provenance.trust());
        metadata.put("installed_at", Instant.now().toString());
        atomicWrite(directory.resolve(METADATA_FILE), MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(metadata));
    }

    private Map<String, Boolean> readEnablement() throws IOException {
        Map<String, Object> state = readObject(ensureRoot().resolve(STATE_FILE));
        Map<String, Object> configs = mapValue(state, "skill_configs");
        Map<String, Boolean> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : configs.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?> config) {
                result.put(entry.getKey(), !Boolean.FALSE.equals(config.get("enabled")));
            }
        }
        return result;
    }

    private void mutateState(Consumer<Map<String, Object>> mutation) {
        mutationLock.lock();
        try {
            Path root = ensureRoot();
            Path lockFile = root.resolve(STATE_LOCK);
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock ignored = channel.lock()) {
                Map<String, Object> state = readObject(root.resolve(STATE_FILE));
                mutation.accept(state);
                long revision = number(state.get("catalog_revision")) + 1;
                state.put("schema_version", 1);
                state.put("catalog_revision", revision);
                state.put("updated_at", Instant.now().toString());
                atomicWrite(root.resolve(STATE_FILE),
                        MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(state));
            }
        } catch (IOException exception) {
            throw failure("STATE_WRITE_FAILED", "Unable to update skill catalog state", exception);
        } finally {
            mutationLock.unlock();
        }
    }

    private void publishRevision() {
        mutateState(ignored -> { });
        revisionListener.accept(catalogRevision());
    }

    private Path ensureRoot() throws IOException {
        Files.createDirectories(workspace);
        if (Files.isSymbolicLink(workspace)) {
            throw new SkillCatalogException("PATH_UNSAFE", "Workspace cannot be a symbolic link");
        }
        Files.createDirectories(skillsRoot);
        if (Files.isSymbolicLink(skillsRoot) || !skillsRoot.toRealPath().startsWith(workspace.toRealPath())) {
            throw new SkillCatalogException("PATH_UNSAFE", "Skills root escapes the workspace");
        }
        return skillsRoot.toRealPath();
    }

    private Path createStagingDirectory() throws IOException {
        return Files.createDirectory(safeChild(ensureRoot(), ".staging-" + UUID.randomUUID()));
    }

    private static Path safeChild(Path parent, String child) {
        Path candidate = parent.resolve(child).normalize();
        if (!candidate.startsWith(parent)) {
            throw new SkillCatalogException("PATH_UNSAFE", "Path escapes the skill root");
        }
        return candidate;
    }

    static String requireName(String name) {
        String normalized = name == null ? "" : name.trim();
        if (!SAFE_NAME.matcher(normalized).matches() || normalized.equals(".") || normalized.equals("..")) {
            throw new SkillCatalogException("SKILL_NAME_INVALID", "Invalid skill name");
        }
        return normalized;
    }

    private static void move(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(source, target);
        }
    }

    private static void atomicWrite(Path target, byte[] content) throws IOException {
        Path temporary = target.resolveSibling("." + target.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            Files.write(temporary, content, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            move(temporary, target);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void deleteOwnedTree(Path root) throws IOException {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static String digestTree(Path directory) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (Stream<Path> paths = Files.walk(directory)) {
                for (Path file : paths.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                        .filter(path -> !path.getFileName().toString().equals(METADATA_FILE))
                        .sorted().toList()) {
                    digest.update(directory.relativize(file).toString().replace('\\', '/').getBytes(StandardCharsets.UTF_8));
                    digest.update((byte) 0);
                    try (InputStream input = Files.newInputStream(file)) {
                        input.transferTo(new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), digest));
                    }
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is not available", exception);
        }
    }

    private static Map<String, Object> readObject(Path file) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return new LinkedHashMap<>();
        }
        if (Files.isSymbolicLink(file)) {
            throw new SkillCatalogException("PATH_UNSAFE", "Catalog metadata cannot be a symbolic link");
        }
        return new LinkedHashMap<>(MAPPER.readValue(file.toFile(), MAP_TYPE));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapValue(Map<String, Object> parent, String key) {
        Object value = parent.get(key);
        return value instanceof Map<?, ?> ? new LinkedHashMap<>((Map<String, Object>) value) : new LinkedHashMap<>();
    }

    private static Map<String, Object> mapCopy(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put(String.valueOf(key), item));
        return Map.copyOf(result);
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof Iterable<?> values)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (Object item : values) {
            String text = text(item);
            if (!text.isBlank()) {
                result.add(text);
            }
        }
        return List.copyOf(result);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private static int firstNonWhitespace(String value) {
        for (int index = 0; index < value.length(); index++) {
            if (!Character.isWhitespace(value.charAt(index))) {
                return index;
            }
        }
        return -1;
    }

    private static SkillCatalogException failure(String code, String message, Throwable cause) {
        return new SkillCatalogException(code, message, cause);
    }

    /** Immutable executable snapshot entry. */
    public record Entry(String name, String description, String version, String source, String origin,
            String checksumSha256, boolean enabled, String trust, String revision,
            List<String> dependencies, List<String> platforms,
            Map<String, Object> execution) {
        public Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("name", name);
            result.put("description", description);
            result.put("version", version);
            result.put("source", source);
            result.put("origin", origin);
            result.put("checksum_sha256", checksumSha256);
            result.put("enabled", enabled);
            result.put("trust", trust);
            result.put("revision", revision);
            result.put("dependencies", dependencies);
            result.put("platforms", platforms);
            result.put("execution", execution);
            return Map.copyOf(result);
        }
    }

    /** Immutable catalog view used by one in-flight agent request. */
    public record Snapshot(String revision, List<Entry> entries) {
    }

    /** Persisted installation provenance. */
    public record Source(String kind, String origin, String checksumSha256, String trust) {
        public Source {
            kind = text(kind).isBlank() ? "local" : text(kind).toLowerCase(Locale.ROOT);
            origin = text(origin);
            checksumSha256 = text(checksumSha256).toLowerCase(Locale.ROOT);
            trust = text(trust).isBlank() ? "local" : text(trust).toLowerCase(Locale.ROOT);
        }
    }

    private record Manifest(String name, String description, String version, List<String> dependencies,
            List<String> platforms, Map<String, Object> execution) {
    }

    /** Stable, non-secret failure contract for RPC mapping. */
    public static final class SkillCatalogException extends RuntimeException {
        private final String code;

        public SkillCatalogException(String code, String message) {
            super(message);
            this.code = code;
        }

        public SkillCatalogException(String code, String message, Throwable cause) {
            super(message, cause);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }
}

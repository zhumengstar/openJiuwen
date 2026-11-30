/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.common.rails.project_memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.DirectoryStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Project memory file discovery and merge.
 *
 * <p>Translates {@code rails/project_memory/files.py}. Collects JiuwenSwarm
 * project-memory files, expands {@code @include} references, applies frontmatter
 * {@code paths:} scoping against the current workspace/cwd, and merges the
 * effective sources into a single prompt section.
 *
 * <h2>Current scope</h2>
 * <ul>
 *   <li>multi-layer discovery: managed -&gt; user -&gt; project (root -&gt; cwd) -&gt; local</li>
 *   <li>fixed-filename + glob-based scanning (+ optional additional directories)</li>
 *   <li>nested git worktree handling</li>
 *   <li>symlink-safe de-duplication</li>
 *   <li>{@code @include} expansion on standalone text lines</li>
 *   <li>frontmatter stripping + workspace-scoped {@code paths:} conditional rules</li>
 *   <li>cache with explicit invalidation and filesystem snapshot fallback</li>
 *   <li>soft char-cap with truncation marker</li>
 * </ul>
 *
 * <h2>Out of current scope (maybe defer to later extensions)</h2>
 * <ul>
 *   <li>HTML block-comment stripping</li>
 *   <li>nested-memory attachment pipeline</li>
 *   <li>approval-gated external includes</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class ProjectMemoryFiles {

    private static final Logger LOG = LoggerFactory.getLogger(ProjectMemoryFiles.class);

    private ProjectMemoryFiles() {
    }

    // -------------------------------------------------------------------------
    // Discovery configuration
    // -------------------------------------------------------------------------

    /** Markers that identify a project root (any one is sufficient). */
    public static final List<String> PROJECT_ROOT_MARKERS = List.of(
            ".git",
            ".jiuwen",
            ".claude",
            "pyproject.toml",
            "package.json",
            "Cargo.toml",
            "go.mod",
            "pom.xml");

    /** Fixed project-memory files as (relative path, kind) pairs. */
    public static final List<Map.Entry<String, String>> PROJECT_MEMORY_FILES = List.of(
            Map.entry("JIUWENSWARM.md", "project"),
            Map.entry(".jiuwen/JIUWENSWARM.md", "project"));

    /** Fixed local-memory files as (relative path, kind) pairs. */
    public static final List<Map.Entry<String, String>> LOCAL_MEMORY_FILES = List.of(
            Map.entry("JIUWENSWARM.local.md", "local"));

    /** Glob patterns scanned under each project directory. */
    public static final List<String> PROJECT_MEMORY_GLOBS = List.of(
            ".jiuwen/rules/*.md");

    /** Absolute (user-home-relative) memory files at the user level. */
    public static final List<String> USER_MEMORY_FILES = List.of(
            "~/.jiuwen/JIUWENSWARM.md");

    /** Glob patterns scanned at the user level. */
    public static final List<String> USER_MEMORY_GLOBS = List.of(
            "~/.jiuwen/rules/*.md");

    /** Absolute memory files at the managed level. */
    public static final List<String> MANAGED_MEMORY_FILES = List.of(
            "/etc/jiuwen/JIUWENSWARM.md");

    /** Glob patterns scanned at the managed level. */
    public static final List<String> MANAGED_MEMORY_GLOBS = List.of(
            "/etc/jiuwen/rules/*.md");

    /** Environment variable for additional project-memory directories. */
    public static final String ADDITIONAL_DIRECTORIES_ENV = "JIUWENSWARM_ADDITIONAL_DIRECTORIES";

    /** Default soft cap on merged content length (characters). */
    public static final int DEFAULT_MAX_CHARS = 60_000;

    /** Per-file character threshold above which a memory file is considered large. */
    public static final int MAX_MEMORY_CHARACTER_COUNT = 40_000;

    /**
     * Priority: smaller = applied first (later = semantically override).
     */
    public static final Map<String, Integer> PRIORITY = Map.of(
            "managed", 10,
            "user", 20,
            "project", 30,
            "local", 40);

    // Closing --- may be followed by a newline OR be the end of file.
    private static final Pattern FRONTMATTER_RE =
            Pattern.compile("^---\\s*\\n(.*?\\n)---\\s*(?:\\n|\\z)", Pattern.DOTALL);
    private static final Pattern FENCE_RE = Pattern.compile("^\\s*(```|~~~)");

    // -------------------------------------------------------------------------
    // Data classes / cache entries
    // -------------------------------------------------------------------------

    /**
     * A single memory file loaded from disk.
     *
     * <p>Mutable POJO (mirrors the non-frozen Python {@code @dataclass}):
     * {@code priority} defaults to {@code 30} and the frontmatter map defaults
     * to an empty map.
     */
    public static final class LoadedMemoryFile {
        private final String path;
        private final String kind;
        private final String content;
        private final Map<String, Object> frontmatter;
        private final int priority;

        public LoadedMemoryFile(String path, String kind, String content) {
            this(path, kind, content, new LinkedHashMap<>(), 30);
        }

        public LoadedMemoryFile(String path, String kind, String content,
                                Map<String, Object> frontmatter, int priority) {
            this.path = path;
            this.kind = kind;
            this.content = content;
            this.frontmatter = frontmatter != null ? frontmatter : new LinkedHashMap<>();
            this.priority = priority;
        }

        public String getPath() {
            return path;
        }

        public String getKind() {
            return kind;
        }

        public String getContent() {
            return content;
        }

        public Map<String, Object> getFrontmatter() {
            return frontmatter;
        }

        public int getPriority() {
            return priority;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof LoadedMemoryFile that)) {
                return false;
            }
            return priority == that.priority
                    && Objects.equals(path, that.path)
                    && Objects.equals(kind, that.kind)
                    && Objects.equals(content, that.content)
                    && Objects.equals(frontmatter, that.frontmatter);
        }

        @Override
        public int hashCode() {
            return Objects.hash(path, kind, content, frontmatter, priority);
        }

        @Override
        public String toString() {
            return "LoadedMemoryFile{path='" + path + "', kind='" + kind
                    + "', priority=" + priority + ", chars=" + (content == null ? 0 : content.length()) + '}';
        }
    }

    /**
     * Information about a nested git worktree: the worktree root and the
     * canonical (main worktree) root. Immutable.
     */
    public static final class GitWorktreeInfo {
        private final Path worktreeRoot;
        private final Path canonicalRoot;

        public GitWorktreeInfo(Path worktreeRoot, Path canonicalRoot) {
            this.worktreeRoot = worktreeRoot;
            this.canonicalRoot = canonicalRoot;
        }

        public Path getWorktreeRoot() {
            return worktreeRoot;
        }

        public Path getCanonicalRoot() {
            return canonicalRoot;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof GitWorktreeInfo that)) {
                return false;
            }
            return Objects.equals(worktreeRoot, that.worktreeRoot)
                    && Objects.equals(canonicalRoot, that.canonicalRoot);
        }

        @Override
        public int hashCode() {
            return Objects.hash(worktreeRoot, canonicalRoot);
        }

        @Override
        public String toString() {
            return "GitWorktreeInfo{worktreeRoot=" + worktreeRoot
                    + ", canonicalRoot=" + canonicalRoot + '}';
        }
    }

    /** A single entry of the filesystem watch snapshot. Immutable. */
    private record WatchEntry(String path, boolean exists, boolean isDir, Long mtimeMillis, Long size) {
    }

    private record DiscoveryCacheEntry(List<LoadedMemoryFile> files, List<WatchEntry> watchSnapshot) {
    }

    private static final Map<CacheKey, DiscoveryCacheEntry> DISCOVERY_CACHE = new ConcurrentHashMap<>();
    private static final ReentrantLock CACHE_LOCK = new ReentrantLock();

    /** Composite cache key: workspace, target, additional dirs. */
    private record CacheKey(String workspace, String target, List<String> additionalDirs) {
    }

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    /**
     * Clear cached discovery results.
     *
     * <p>When {@code workspace} is provided, only cache entries rooted at that
     * workspace are removed; otherwise the full cache is cleared.
     *
     * @param workspace workspace path to scope the clear, or {@code null} to clear all
     */
    public static void clearProjectMemoryCache(String workspace) {
        CACHE_LOCK.lock();
        try {
            if (workspace == null) {
                DISCOVERY_CACHE.clear();
                return;
            }
            String workspaceKey = safeResolve(Paths.get(workspace));
            List<CacheKey> staleKeys = new ArrayList<>();
            for (CacheKey key : DISCOVERY_CACHE.keySet()) {
                if (key.workspace.equals(workspaceKey)) {
                    staleKeys.add(key);
                }
            }
            for (CacheKey key : staleKeys) {
                DISCOVERY_CACHE.remove(key);
            }
        } finally {
            CACHE_LOCK.unlock();
        }
    }

    /**
     * Walk up from {@code cwd} to find the first directory containing a root marker.
     *
     * @param cwd starting directory
     * @return the project root, or {@code null} if none found
     */
    public static Path findProjectRoot(String cwd) {
        Path current;
        try {
            current = Paths.get(cwd).toAbsolutePath().normalize();
        } catch (Exception e) {
            return null;
        }
        Path cursor = current;
        while (cursor != null) {
            for (String marker : PROJECT_ROOT_MARKERS) {
                try {
                    if (Files.exists(cursor.resolve(marker))) {
                        return cursor;
                    }
                } catch (Exception e) {
                    // continue to next marker
                }
            }
            if (cursor.getParent() == null || cursor.getParent().equals(cursor)) {
                break;
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    /**
     * Discover and load every applicable memory file.
     *
     * <p>Order (low priority first):
     * managed -&gt; user -&gt; project (root -&gt; cwd, each directory contributes) -&gt; local.
     *
     * @param workspace            workspace root path
     * @param targetPath           target path for frontmatter scoping (defaults to workspace)
     * @param additionalDirectories extra directories to scan (may be {@code null})
     * @return list of loaded memory files, sorted by priority
     */
    public static List<LoadedMemoryFile> discoverAndLoadMemoryFiles(
            String workspace, String targetPath, List<String> additionalDirectories) {
        Path workspacePath = Paths.get(workspace);
        String workspaceKey = safeResolve(workspacePath);
        String targetKey = safeResolve(Paths.get(targetPath != null ? targetPath : workspaceKey));
        List<String> normalizedAdditionalDirs = normalizeAdditionalDirectories(
                additionalDirectories, Paths.get(workspaceKey));
        CacheKey cacheKey = new CacheKey(workspaceKey, targetKey, normalizedAdditionalDirs);

        CACHE_LOCK.lock();
        try {
            DiscoveryCacheEntry cached = DISCOVERY_CACHE.get(cacheKey);
            if (cached != null
                    && snapshotEquals(cached.watchSnapshot, buildWatchSnapshot(extractPaths(cached.watchSnapshot)))) {
                return new ArrayList<>(cached.files);
            }
        } finally {
            CACHE_LOCK.unlock();
        }

        List<LoadedMemoryFile> files = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Set<String> watchPaths = new LinkedHashSet<>();

        // managed layer
        for (String raw : MANAGED_MEMORY_FILES) {
            tryLoadSingle(raw, "managed", files, seen, targetKey, watchPaths);
        }
        scanAbsoluteGlobs(MANAGED_MEMORY_GLOBS, "managed", files, seen, targetKey, watchPaths);

        // user layer
        for (String raw : USER_MEMORY_FILES) {
            tryLoadSingle(raw, "user", files, seen, targetKey, watchPaths);
        }
        scanAbsoluteGlobs(USER_MEMORY_GLOBS, "user", files, seen, targetKey, watchPaths);

        // project + local layers
        Path projectRootPath = findProjectRoot(workspaceKey);
        Path projectRoot = projectRootPath != null ? projectRootPath : Paths.get(workspaceKey);
        if (projectRoot != null) {
            Path cwd;
            try {
                cwd = Paths.get(workspaceKey);
            } catch (Exception e) {
                cwd = projectRoot;
            }

            GitWorktreeInfo worktreeInfo = detectGitWorktree(cwd);
            Path scanRoot = projectRoot;
            if (worktreeInfo != null
                    && !Objects.equals(worktreeInfo.getCanonicalRoot(), worktreeInfo.getWorktreeRoot())
                    && isRelativeTo(projectRoot, worktreeInfo.getCanonicalRoot())) {
                scanRoot = worktreeInfo.getCanonicalRoot();
            }

            List<Path> walkDirs = new ArrayList<>();
            Path current = cwd;
            while (true) {
                walkDirs.add(current);
                if (current.equals(scanRoot) || current.getParent() == null
                        || current.getParent().equals(current)) {
                    break;
                }
                current = current.getParent();
            }
            Collections.reverse(walkDirs);

            for (Path d : walkDirs) {
                watchPaths.add(safeResolve(d));
                boolean skipProject = shouldSkipProjectDir(d, worktreeInfo);
                if (!skipProject) {
                    scanRelativeFiles(d, PROJECT_MEMORY_FILES, files, seen, targetKey, watchPaths);
                    scanRelativeGlobs(d, PROJECT_MEMORY_GLOBS, "project", files, seen, targetKey, watchPaths);
                }
                scanRelativeFiles(d, LOCAL_MEMORY_FILES, files, seen, targetKey, watchPaths);
            }
        }

        // additional directories
        for (String rawDir : normalizedAdditionalDirs) {
            Path extraDir = Paths.get(rawDir);
            watchPaths.add(safeResolve(extraDir));
            scanRelativeFiles(extraDir, PROJECT_MEMORY_FILES, files, seen, targetKey, watchPaths);
            scanRelativeGlobs(extraDir, PROJECT_MEMORY_GLOBS, "project", files, seen, targetKey, watchPaths);
            scanRelativeFiles(extraDir, LOCAL_MEMORY_FILES, files, seen, targetKey, watchPaths);
        }

        // Stable sort by priority (preserves discovery order within same priority).
        files.sort((a, b) -> Integer.compare(a.priority, b.priority));
        List<WatchEntry> snapshot = buildWatchSnapshot(watchPaths);
        CACHE_LOCK.lock();
        try {
            DISCOVERY_CACHE.put(cacheKey, new DiscoveryCacheEntry(
                    new ArrayList<>(files), snapshot));
        } finally {
            CACHE_LOCK.unlock();
        }
        return files;
    }

    /**
     * Merge files into a single text block with per-file headers.
     *
     * <p>Applies a soft cap at {@code maxChars} and appends a truncation marker
     * when exceeded.
     *
     * @param files    the loaded memory files
     * @param maxChars soft cap on total characters
     * @return merged text block
     */
    public static String mergeMemoryContent(List<LoadedMemoryFile> files, int maxChars) {
        List<String> parts = new ArrayList<>();
        int total = 0;
        String truncatedAt = null;
        for (LoadedMemoryFile f : files) {
            String chunk = "### " + f.kind + " memory -- " + shortPath(f.path) + "\n" + f.content + "\n";
            if (total + chunk.length() > maxChars) {
                int remaining = maxChars - total;
                if (remaining > 200) {
                    parts.add(chunk.substring(0, remaining));
                }
                truncatedAt = f.path;
                break;
            }
            parts.add(chunk);
            total += chunk.length();
        }
        String merged = String.join("\n", parts).strip();
        if (truncatedAt != null) {
            LOG.warn("[project_memory] merged content exceeded max_chars={}; truncated at {}",
                    maxChars, truncatedAt);
            merged += "\n\n<!-- project memory truncated (> max_chars) -->";
        }
        return merged;
    }

    /** Convenience overload using {@link #DEFAULT_MAX_CHARS}. */
    public static String mergeMemoryContent(List<LoadedMemoryFile> files) {
        return mergeMemoryContent(files, DEFAULT_MAX_CHARS);
    }

    /**
     * Return warning maps for memory files exceeding the per-file character threshold.
     *
     * @param files     the loaded memory files
     * @param threshold per-file character threshold
     * @return list of warning maps (one per offending file)
     */
    public static List<Map<String, Object>> getLargeMemoryFiles(List<LoadedMemoryFile> files, int threshold) {
        List<Map<String, Object>> warnings = new ArrayList<>();
        for (LoadedMemoryFile f : files) {
            int charCount = f.content != null ? f.content.length() : 0;
            if (charCount > threshold) {
                Map<String, Object> warning = new LinkedHashMap<>();
                warning.put("path", f.path);
                warning.put("kind", f.kind);
                warning.put("char_count", charCount);
                warning.put("threshold", threshold);
                warning.put("message", "Large " + shortPath(f.path) + " (" + charCount
                        + " chars > " + threshold + ") will impact performance");
                warnings.add(warning);
            }
        }
        return warnings;
    }

    /** Convenience overload using {@link #MAX_MEMORY_CHARACTER_COUNT}. */
    public static List<Map<String, Object>> getLargeMemoryFiles(List<LoadedMemoryFile> files) {
        return getLargeMemoryFiles(files, MAX_MEMORY_CHARACTER_COUNT);
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    /**
     * Normalize additional directories, applying user-home expansion, resolving
     * relative paths against the workspace, and de-duplicating by resolved path.
     */
    private static List<String> normalizeAdditionalDirectories(List<String> additionalDirectories, Path workspace) {
        if (additionalDirectories == null) {
            String envValue = System.getenv(ADDITIONAL_DIRECTORIES_ENV);
            if (envValue == null) {
                envValue = "";
            }
            List<String> envList = new ArrayList<>();
            for (String item : envValue.split(Pattern.quote(File.pathSeparator))) {
                String trimmed = item.trim();
                if (!trimmed.isEmpty()) {
                    envList.add(trimmed);
                }
            }
            additionalDirectories = envList;
        }
        List<String> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : additionalDirectories) {
            Path candidate = Paths.get(expandUser(String.valueOf(raw)));
            if (!candidate.isAbsolute() && workspace != null) {
                candidate = workspace.resolve(candidate);
            }
            String normalized = safeResolve(candidate);
            if (seen.contains(normalized)) {
                continue;
            }
            seen.add(normalized);
            result.add(normalized);
        }
        return result;
    }

    /** Scan a list of (relative path, kind) entries under {@code baseDir}. */
    private static void scanRelativeFiles(Path baseDir, List<Map.Entry<String, String>> entries,
                                          List<LoadedMemoryFile> out, Set<String> seen,
                                          String targetPath, Set<String> watchPaths) {
        for (Map.Entry<String, String> entry : entries) {
            String rel = entry.getKey();
            String kind = entry.getValue();
            watchPaths.add(safeResolve(baseDir));
            Path absPath = baseDir.resolve(rel);
            if (Files.isRegularFile(absPath)) {
                loadPath(absPath, kind, out, seen, targetPath, watchPaths);
            }
        }
    }

    /** Scan glob patterns under {@code baseDir} (single-level {@code *} match). */
    private static void scanRelativeGlobs(Path baseDir, List<String> patterns, String kind,
                                          List<LoadedMemoryFile> out, Set<String> seen,
                                          String targetPath, Set<String> watchPaths) {
        for (String pattern : patterns) {
            Path patternParent = baseDir.resolve(pattern).getParent();
            if (patternParent != null) {
                watchPaths.add(safeResolve(patternParent));
            }
            List<Path> matched = globMatch(baseDir, pattern);
            Collections.sort(matched);
            for (Path path : matched) {
                if (Files.isRegularFile(path)) {
                    loadPath(path, kind, out, seen, targetPath, watchPaths);
                }
            }
        }
    }

    /** Scan absolute glob patterns (after user-home expansion). */
    private static void scanAbsoluteGlobs(List<String> patterns, String kind,
                                           List<LoadedMemoryFile> out, Set<String> seen,
                                           String targetPath, Set<String> watchPaths) {
        for (String rawPattern : patterns) {
            String expanded = expandUser(rawPattern);
            Path expandedPath = Paths.get(expanded);
            Path parent = expandedPath.getParent();
            if (parent != null) {
                watchPaths.add(safeResolve(parent));
            }
            List<Path> matched = globMatchAbsolutePath(expanded);
            Collections.sort(matched);
            for (Path path : matched) {
                if (Files.isRegularFile(path)) {
                    loadPath(path, kind, out, seen, targetPath, watchPaths);
                }
            }
        }
    }

    /** Try to load a single absolute memory file path. */
    private static void tryLoadSingle(String raw, String kind, List<LoadedMemoryFile> out,
                                      Set<String> seen, String targetPath, Set<String> watchPaths) {
        String expanded = expandUser(raw);
        Path path = Paths.get(expanded);
        Path parent = path.getParent();
        if (parent != null) {
            watchPaths.add(safeResolve(parent));
        }
        if (Files.isRegularFile(path)) {
            loadPath(path, kind, out, seen, targetPath, watchPaths);
        }
    }

    /**
     * Load a memory file: resolve, de-duplicate, read, parse frontmatter, scope
     * via {@code paths:}, expand {@code @include} directives, and append to {@code out}.
     */
    private static void loadPath(Path path, String kind, List<LoadedMemoryFile> out,
                                 Set<String> seen, String targetPath, Set<String> watchPaths) {
        String resolved;
        try {
            resolved = path.toRealPath().toString();
        } catch (Exception e) {
            return;
        }
        watchPaths.add(resolved);
        if (seen.contains(resolved)) {
            return;
        }
        seen.add(resolved);
        String raw;
        try {
            raw = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        } catch (MalformedInputException e) {
            LOG.warn("[project_memory] failed to read {}: {}", resolved, e.getMessage());
            return;
        } catch (IOException e) {
            LOG.warn("[project_memory] failed to read {}: {}", resolved, e.getMessage());
            return;
        }

        Map.Entry<Map<String, Object>, String> parsed = parseFrontmatter(raw);
        Map<String, Object> frontmatter = parsed.getKey();
        String body = parsed.getValue();
        if (!frontmatterPathsMatch(frontmatter, path, targetPath)) {
            return;
        }

        String bodyWithoutIncludes = expandIncludes(
                body, path, kind, out, seen, targetPath, watchPaths);
        String bodyStripped = bodyWithoutIncludes.strip();
        if (bodyStripped.isEmpty()) {
            return;
        }
        out.add(new LoadedMemoryFile(
                resolved,
                kind,
                bodyStripped,
                frontmatter,
                PRIORITY.getOrDefault(kind, 30)));
    }

    /**
     * Expand {@code @include} directives in a body, loading included files into
     * {@code out} and returning the body text without the include lines.
     */
    private static String expandIncludes(String body, Path currentPath, String kind,
                                          List<LoadedMemoryFile> out, Set<String> seen,
                                          String targetPath, Set<String> watchPaths) {
        List<String> keptLines = new ArrayList<>();
        boolean inFence = false;

        for (String line : body.split("\n", -1)) {
            if (FENCE_RE.matcher(line).find()) {
                inFence = !inFence;
                keptLines.add(line);
                continue;
            }
            if (inFence) {
                keptLines.add(line);
                continue;
            }
            String includeSpec = extractIncludeSpec(line);
            if (includeSpec == null) {
                keptLines.add(line);
                continue;
            }
            Path includePath = resolveIncludePath(includeSpec, currentPath);
            if (includePath == null) {
                continue;
            }
            Path parent = includePath.getParent();
            if (parent != null) {
                watchPaths.add(safeResolve(parent));
            }
            watchPaths.add(safeResolve(includePath));
            if (!Files.isRegularFile(includePath)) {
                continue;
            }
            loadPath(includePath, kind, out, seen, targetPath, watchPaths);
        }
        return String.join("\n", keptLines);
    }

    /** Extract an include spec from a standalone line, or {@code null} if not an include. */
    private static String extractIncludeSpec(String line) {
        String stripped = line.strip();
        if (stripped.isEmpty()) {
            return null;
        }
        if (stripped.startsWith("@include ")) {
            return stripped.substring("@include ".length()).strip();
        }
        if (stripped.startsWith("@") && !stripped.startsWith("@@")) {
            return stripped.substring(1).strip();
        }
        return null;
    }

    /** Resolve an include spec to a concrete path, or {@code null} if empty/invalid. */
    private static Path resolveIncludePath(String spec, Path currentPath) {
        String cleaned = spec.strip();
        // strip surrounding quotes
        if (cleaned.length() >= 2
                && ((cleaned.startsWith("\"") && cleaned.endsWith("\""))
                || (cleaned.startsWith("'") && cleaned.endsWith("'")))) {
            cleaned = cleaned.substring(1, cleaned.length() - 1).strip();
        }
        if (cleaned.isEmpty()) {
            return null;
        }
        if (cleaned.startsWith("~/")) {
            return Paths.get(expandUser(cleaned));
        }
        if (cleaned.startsWith("/")) {
            return Paths.get(cleaned);
        }
        // relative ("./" or "../" or bare name) resolves against current file's parent
        Path base = currentPath.getParent();
        if (base == null) {
            base = Paths.get(".");
        }
        try {
            return base.resolve(cleaned).toAbsolutePath().normalize();
        } catch (Exception e) {
            return null;
        }
    }

    /** Whether the frontmatter {@code paths:} rules match the target path. */
    private static boolean frontmatterPathsMatch(Map<String, Object> frontmatter, Path path, String targetPath) {
        List<String> globs = extractPathsGlobs(frontmatter);
        if (globs.isEmpty()) {
            return true;
        }
        return pathsMatchTarget(globs, path, targetPath);
    }

    /** Extract the list of path glob patterns from frontmatter's {@code paths} key. */
    private static List<String> extractPathsGlobs(Map<String, Object> frontmatter) {
        if (frontmatter == null) {
            return List.of();
        }
        Object raw = frontmatter.get("paths");
        if (raw == null) {
            return List.of();
        }
        if (raw instanceof String s) {
            String trimmed = s.strip();
            return trimmed.isEmpty() ? List.of() : List.of(trimmed);
        }
        if (raw instanceof List<?> list) {
            List<String> result = new ArrayList<>();
            for (Object item : list) {
                String str = String.valueOf(item).strip();
                if (!str.isEmpty()) {
                    result.add(str);
                }
            }
            return result;
        }
        return List.of();
    }

    /**
     * Match {@code paths:} globs against the current workspace/cwd path.
     *
     * <p>This rail runs before each model call and does not have a stable notion
     * of "current target file" in the surrounding business flow, so scoped rules
     * are evaluated against the active workspace/cwd for the turn.
     */
    private static boolean pathsMatchTarget(List<String> globs, Path rulePath, String targetPath) {
        String relativePosix;
        try {
            Path target = Paths.get(targetPath).toRealPath();
            Path projectRoot = findProjectRoot(target.toString());
            Path ruleBase;
            if (projectRoot != null && !isRelativeTo(rulePath, projectRoot)) {
                ruleBase = projectRoot;
            } else {
                ruleBase = rulePath.getParent();
                Path cursor = rulePath.getParent();
                while (cursor != null) {
                    String name = cursor.getFileName() != null ? cursor.getFileName().toString() : "";
                    if (".jiuwen".equals(name) || ".claude".equals(name)) {
                        ruleBase = cursor.getParent();
                        break;
                    }
                    if (cursor.getParent() == null || cursor.getParent().equals(cursor)) {
                        break;
                    }
                    cursor = cursor.getParent();
                }
            }
            Path ruleBaseResolved = ruleBase.toRealPath();
            relativePosix = relativizePosix(target, ruleBaseResolved);
        } catch (Exception e) {
            return false;
        }

        Set<String> candidates;
        if (!relativePosix.isEmpty()) {
            String trail = posixNormpath(relativePosix + "/.") + "/";
            String withDirMagic = relativePosix + "/__dir__";
            candidates = new LinkedHashSet<>(Arrays.asList(relativePosix, trail, withDirMagic));
        } else {
            candidates = new LinkedHashSet<>(Arrays.asList("", "/", "/__dir__", ".", "__dir__"));
        }

        for (String globPattern : globs) {
            String normalized = globPattern.strip();
            // lstrip "./"
            while (normalized.startsWith("./")) {
                normalized = normalized.substring(2);
            }
            normalized = normalized.replace("\\", "/");
            if (normalized.isEmpty()) {
                continue;
            }
            for (String candidate : candidates) {
                if (fnmatchCase(candidate, normalized)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Return {@code (frontmatter map, body)} using lightweight YAML parsing.
     *
     * <p>The frontmatter is delimited by leading {@code ---} lines; parsing only
     * recognizes simple key: value pairs, inline lists ({@code [a, b]}), and
     * block lists ({@code - item}).
     */
    private static Map.Entry<Map<String, Object>, String> parseFrontmatter(String raw) {
        Matcher match = FRONTMATTER_RE.matcher(raw);
        if (!match.find() || match.start() != 0) {
            return Map.entry(new LinkedHashMap<>(), raw);
        }
        String frontmatterText = match.group(1);
        String body = raw.substring(match.end());
        List<String> lines = Arrays.asList(frontmatterText.split("\n", -1));
        Map<String, Object> result = new LinkedHashMap<>();
        int idx = 0;
        while (idx < lines.size()) {
            String line = lines.get(idx);
            String stripped = line.strip();
            if (stripped.isEmpty() || stripped.startsWith("#") || !line.contains(":")) {
                idx++;
                continue;
            }
            int colon = line.indexOf(':');
            String key = line.substring(0, colon).strip();
            String value = line.substring(colon + 1).strip();
            if (!value.isEmpty()) {
                result.put(key, parseFrontmatterValue(value));
                idx++;
                continue;
            }
            // block value: collect continuation lines
            List<String> block = new ArrayList<>();
            idx++;
            while (idx < lines.size()) {
                String nxt = lines.get(idx);
                String nxtStripped = nxt.strip();
                if (nxtStripped.isEmpty()) {
                    idx++;
                    continue;
                }
                if (!(nxt.startsWith(" ") || nxt.startsWith("\t"))
                        && nxt.contains(":")
                        && !nxtStripped.startsWith("-")) {
                    break;
                }
                block.add(nxtStripped);
                idx++;
            }
            result.put(key, parseFrontmatterBlock(block));
        }
        return Map.entry(result, body);
    }

    /** Parse a single frontmatter scalar value (string, bool, null, or inline list). */
    private static Object parseFrontmatterValue(String value) {
        value = value.strip();
        if (value.isEmpty()) {
            return "";
        }
        if (value.startsWith("[") && value.endsWith("]")) {
            List<String> parsedList = parseInlineFrontmatterList(value);
            if (parsedList != null) {
                return parsedList;
            }
        }
        String lowered = value.toLowerCase();
        if ("true".equals(lowered)) {
            return Boolean.TRUE;
        }
        if ("false".equals(lowered)) {
            return Boolean.FALSE;
        }
        if ("null".equals(lowered) || "none".equals(lowered)) {
            return null;
        }
        return stripQuotes(value);
    }

    /** Parse an inline frontmatter list like {@code [a, "b", c]}. */
    private static List<String> parseInlineFrontmatterList(String value) {
        String inner = value.substring(1, value.length() - 1).strip();
        if (inner.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> items = new ArrayList<>();
        List<String> current = new ArrayList<>();
        Character quote = null;
        boolean escaped = false;

        for (char ch : inner.toCharArray()) {
            if (quote != null) {
                if (escaped) {
                    current.add(String.valueOf(ch));
                    escaped = false;
                    continue;
                }
                if (ch == '\\') {
                    escaped = true;
                    continue;
                }
                if (ch == quote) {
                    quote = null;
                    continue;
                }
                current.add(String.valueOf(ch));
                continue;
            }
            if (ch == '"' || ch == '\'') {
                quote = ch;
                continue;
            }
            if (ch == ',') {
                String item = String.join("", current).strip();
                if (!item.isEmpty()) {
                    items.add(stripQuotes(item));
                }
                current = new ArrayList<>();
                continue;
            }
            current.add(String.valueOf(ch));
        }
        if (quote != null) {
            return null;
        }
        String tail = String.join("", current).strip();
        if (!tail.isEmpty()) {
            items.add(stripQuotes(tail));
        }
        return items;
    }

    /** Parse a block frontmatter value (list of stripped lines). */
    private static List<String> parseFrontmatterBlock(List<String> lines) {
        if (lines.isEmpty()) {
            return new ArrayList<>();
        }
        boolean allDash = true;
        for (String line : lines) {
            if (!line.startsWith("-")) {
                allDash = false;
                break;
            }
        }
        if (allDash) {
            List<String> result = new ArrayList<>();
            for (String line : lines) {
                String rest = line.substring(1).strip();
                if (!rest.isEmpty()) {
                    result.add(stripQuotes(rest));
                }
            }
            return result;
        }
        List<String> result = new ArrayList<>();
        for (String line : lines) {
            String stripped = line.strip();
            if (!stripped.isEmpty()) {
                result.add(stripQuotes(stripped));
            }
        }
        return result;
    }

    /** Detect a nested git worktree by invoking {@code git rev-parse}. */
    private static GitWorktreeInfo detectGitWorktree(Path cwd) {
        Path worktreeRoot = gitPath(cwd, "rev-parse", "--show-toplevel");
        Path commonDir = gitPath(cwd, "rev-parse", "--path-format=absolute", "--git-common-dir");
        if (worktreeRoot == null || commonDir == null) {
            return null;
        }
        Path canonicalRoot = canonicalRootFromCommonDir(commonDir);
        if (canonicalRoot == null) {
            return null;
        }
        return new GitWorktreeInfo(worktreeRoot, canonicalRoot);
    }

    /** Resolve the git executable path once (manually cached, replaces {@code lru_cache}). */
    private static volatile String cachedGitExecutable;
    private static volatile boolean gitExecutableResolved = false;

    private static String gitExecutable() {
        if (gitExecutableResolved) {
            return cachedGitExecutable;
        }
        synchronized (ProjectMemoryFiles.class) {
            if (gitExecutableResolved) {
                return cachedGitExecutable;
            }
            String candidate = whichGit();
            if (candidate == null) {
                cachedGitExecutable = null;
            } else {
                try {
                    cachedGitExecutable = Paths.get(candidate).toRealPath().toString();
                } catch (Exception e) {
                    cachedGitExecutable = candidate;
                }
            }
            gitExecutableResolved = true;
            return cachedGitExecutable;
        }
    }

    /** Reset the git-executable cache (mirrors {@code lru_cache.clear()}). */
    private static void clearGitExecutableCache() {
        synchronized (ProjectMemoryFiles.class) {
            cachedGitExecutable = null;
            gitExecutableResolved = false;
        }
    }

    /** Locate {@code git} on PATH (mirrors {@code shutil.which}). */
    private static String whichGit() {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null || pathEnv.isEmpty()) {
            return null;
        }
        String[] dirs = pathEnv.split(Pattern.quote(File.pathSeparator));
        boolean isWindows = System.getProperty("os.name", "").toLowerCase().contains("win");
        for (String dir : dirs) {
            if (dir.isEmpty()) {
                continue;
            }
            File exe = new File(dir, isWindows ? "git.exe" : "git");
            if (exe.isFile()) {
                return exe.getAbsolutePath();
            }
            if (isWindows) {
                exe = new File(dir, "git");
                if (exe.isFile()) {
                    return exe.getAbsolutePath();
                }
            }
        }
        return null;
    }

    /** Run a git command in {@code cwd} and return the trimmed stdout as a resolved path. */
    private static Path gitPath(Path cwd, String... args) {
        String gitExe = gitExecutable();
        if (gitExe == null) {
            return null;
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(gitExe);
        cmd.add("-C");
        cmd.add(cwd.toString());
        Collections.addAll(cmd, args);
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(false);
            Process process = pb.start();
            byte[] out = process.getInputStream().readAllBytes();
            byte[] err = process.getErrorStream().readAllBytes();
            boolean finished = process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return null;
            }
            int exit = process.exitValue();
            if (exit != 0) {
                return null;
            }
            String output = new String(out, StandardCharsets.UTF_8).strip();
            if (output.isEmpty()) {
                return null;
            }
            try {
                return Paths.get(output).toRealPath();
            } catch (Exception e) {
                return null;
            }
        } catch (Exception e) {
            return null;
        }
    }

    /** Derive the canonical (main worktree) root from a {@code --git-common-dir} path. */
    private static Path canonicalRootFromCommonDir(Path commonDir) {
        String name = commonDir.getFileName() != null ? commonDir.getFileName().toString() : "";
        if (".git".equals(name)) {
            return commonDir.getParent();
        }
        Path parent = commonDir.getParent();
        if (parent != null) {
            String parentName = parent.getFileName() != null ? parent.getFileName().toString() : "";
            Path grandparent = parent.getParent();
            if ("worktrees".equals(parentName) && grandparent != null) {
                String grandparentName = grandparent.getFileName() != null
                        ? grandparent.getFileName().toString() : "";
                if (".git".equals(grandparentName)) {
                    return grandparent.getParent();
                }
            }
        }
        return null;
    }

    /** Whether a project directory should be skipped during scanning (worktree-aware). */
    private static boolean shouldSkipProjectDir(Path directory, GitWorktreeInfo worktreeInfo) {
        if (worktreeInfo == null) {
            return false;
        }
        if (Objects.equals(worktreeInfo.getCanonicalRoot(), worktreeInfo.getWorktreeRoot())) {
            return false;
        }
        return isRelativeTo(directory, worktreeInfo.getCanonicalRoot())
                && !isRelativeTo(directory, worktreeInfo.getWorktreeRoot());
    }

    /**
     * Build a filesystem watch snapshot for the given paths: existence, is-dir,
     * mtime (millis), and size (for files).
     */
    private static List<WatchEntry> buildWatchSnapshot(Iterable<String> paths) {
        Set<String> deduped = new java.util.TreeSet<>();
        for (String p : paths) {
            if (p != null && !p.strip().isEmpty()) {
                deduped.add(p);
            }
        }
        List<WatchEntry> snapshot = new ArrayList<>();
        for (String raw : deduped) {
            Path path = Paths.get(raw);
            try {
                BasicFileAttributes attrs =
                        Files.readAttributes(path, BasicFileAttributes.class);
                Long size = attrs.isDirectory() ? null : attrs.size();
                snapshot.add(new WatchEntry(raw, true, attrs.isDirectory(),
                        attrs.lastModifiedTime().toMillis(), size));
            } catch (IOException e) {
                snapshot.add(new WatchEntry(raw, false, false, null, null));
            }
        }
        return snapshot;
    }

    /** Extract just the path strings from a watch snapshot. */
    private static List<String> extractPaths(List<WatchEntry> snapshot) {
        List<String> result = new ArrayList<>();
        for (WatchEntry entry : snapshot) {
            result.add(entry.path());
        }
        return result;
    }

    /** Compare two watch snapshots for equality (path + attrs). */
    private static boolean snapshotEquals(List<WatchEntry> a, List<WatchEntry> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            WatchEntry ea = a.get(i);
            WatchEntry eb = b.get(i);
            if (!Objects.equals(ea.path(), eb.path())
                    || ea.exists() != eb.exists()
                    || ea.isDir() != eb.isDir()
                    || !Objects.equals(ea.mtimeMillis(), eb.mtimeMillis())
                    || !Objects.equals(ea.size(), eb.size())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether {@code path} is contained within {@code root} (both resolved).
     * Mirrors Python's {@code Path.relative_to}, which raises {@code ValueError}
     * when {@code path} is not a descendant of {@code root}: Java's
     * {@link Path#relativize} does not raise, so we reject any relative path
     * that contains a {@code ..} component.
     */
    private static boolean isRelativeTo(Path path, Path root) {
        try {
            Path resolvedPath = path.toRealPath();
            Path resolvedRoot = root.toRealPath();
            Path relative = resolvedRoot.relativize(resolvedPath);
            for (Path name : relative) {
                String s = name.toString();
                if (s.equals("..") || s.equals("~")) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Relativize {@code target} against {@code base} and return the posix-style
     * relative path. Throws {@link IllegalArgumentException} when {@code target} is
     * not a descendant of {@code base} (i.e. the relative path escapes via
     * {@code ..}).
     */
    private static String relativizePosix(Path target, Path base) {
        Path relative = base.relativize(target);
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Path name : relative) {
            String s = name.toString();
            if (s.equals("..")) {
                throw new IllegalArgumentException("target not relative to base");
            }
            if (!first) {
                sb.append('/');
            }
            sb.append(s);
            first = false;
        }
        return sb.toString();
    }

    /** Resolve a path to a real (canonical) string, falling back to the raw string on failure. */
    private static String safeResolve(Path path) {
        try {
            return path.toRealPath().toString();
        } catch (Exception e) {
            return path.toString();
        }
    }

    /** Shorten a path by collapsing the user home directory prefix to {@code ~}. */
    private static String shortPath(String path) {
        String home = System.getProperty("user.home");
        if (home == null || home.isEmpty()) {
            return path;
        }
        if (path.startsWith(home)) {
            return "~" + path.substring(home.length());
        }
        return path;
    }

    /** Expand a leading {@code ~} to the user home directory. */
    private static String expandUser(String path) {
        if (path == null) {
            return null;
        }
        // Python's os.path.expanduser treats "~" and "~/..." (posix separator);
        // Paths.get accepts "/" on all platforms, so we keep the slash as-is.
        if (path.equals("~") || path.startsWith("~/")) {
            String home = System.getProperty("user.home");
            if (home != null && !home.isEmpty()) {
                if (path.equals("~")) {
                    return home;
                }
                return home + path.substring(1);
            }
        }
        return path;
    }

    /** Strip one layer of surrounding {@code "} or {@code '} quotes. */
    private static String stripQuotes(String value) {
        if (value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'")))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    /**
     * Match a candidate string against an fnmatch-style glob pattern
     * (mirrors Python's {@code fnmatch.fnmatchcase}, case-sensitive).
     */
    private static boolean fnmatchCase(String candidate, String pattern) {
        return candidate.matches(globToRegex(pattern));
    }

    /** Convert an fnmatch glob to a Java regex string (anchored, full match). */
    private static String globToRegex(String pattern) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            switch (c) {
                case '*' -> sb.append(".*");
                case '?' -> sb.append('.');
                case '[' -> sb.append('[');
                case ']' -> sb.append(']');
                default -> {
                    if ("\\.[]{}()*+-?^$|".indexOf(c) >= 0) {
                        sb.append('\\');
                    }
                    sb.append(c);
                }
            }
        }
        sb.insert(0, '^');
        sb.append('$');
        return sb.toString();
    }

    /**
     * Resolve a single-level glob like {@code dir/sub/*.md} relative to {@code baseDir}:
     * walk the literal directory segments, then match the final segment against
     * each sibling. Returns regular files.
     */
    private static List<Path> globMatch(Path baseDir, String pattern) {
        List<Path> result = new ArrayList<>();
        String normalized = pattern.replace("\\", "/");
        String[] parts = normalized.split("/");
        // The directory portion is everything except the last segment.
        Path dir = baseDir;
        for (int i = 0; i < parts.length - 1; i++) {
            String seg = parts[i];
            if (seg.isEmpty() || seg.equals(".")) {
                continue;
            }
            if (containsGlob(seg)) {
                // Only literal directory segments are supported (single-level file glob).
                return result;
            }
            dir = dir.resolve(seg);
        }
        String last = parts.length > 0 ? parts[parts.length - 1] : "";
        if (last.isEmpty()) {
            return result;
        }
        if (!containsGlob(last)) {
            // Literal filename: return it directly if it is a regular file.
            Path candidate = dir.resolve(last);
            if (Files.isRegularFile(candidate)) {
                result.add(candidate);
            }
            return result;
        }
        String regex = "^" + globToRegexNoAnchor(last) + "$";
        Pattern compiled = Pattern.compile(regex);
        if (!Files.isDirectory(dir)) {
            return result;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path entry : stream) {
                String name = entry.getFileName() != null ? entry.getFileName().toString() : "";
                if (compiled.matcher(name).matches() && Files.isRegularFile(entry)) {
                    result.add(entry);
                }
            }
        } catch (IOException e) {
            // ignore unreadable directory
        }
        return result;
    }

    /**
     * Resolve a single-level glob specified as an absolute path
     * (e.g. {@code /etc/jiuwen/rules/*.md}): walk the literal directory segments,
     * then match the final segment against each sibling. Returns regular files.
     */
    private static List<Path> globMatchAbsolutePath(String absolutePattern) {
        List<Path> result = new ArrayList<>();
        String normalized = absolutePattern.replace("\\", "/");
        // Preserve leading slash on posix systems.
        boolean absolute = normalized.startsWith("/");
        String[] parts = normalized.split("/");
        Path dir = absolute ? Paths.get("/") : Paths.get("");
        // Walk all but the last segment as literal directory segments.
        int lastIdx;
        for (lastIdx = 0; lastIdx < parts.length; lastIdx++) {
            if (lastIdx == parts.length - 1) {
                break;
            }
            String seg = parts[lastIdx];
            if (seg.isEmpty() || seg.equals(".")) {
                continue;
            }
            if (containsGlob(seg)) {
                return result;
            }
            dir = dir.resolve(seg);
        }
        String last = parts.length > 0 ? parts[parts.length - 1] : "";
        if (last.isEmpty()) {
            return result;
        }
        if (!containsGlob(last)) {
            // Literal filename: return it directly if it is a regular file.
            Path candidate = dir.resolve(last);
            if (Files.isRegularFile(candidate)) {
                result.add(candidate);
            }
            return result;
        }
        String regex = "^" + globToRegexNoAnchor(last) + "$";
        Pattern compiled = Pattern.compile(regex);
        if (!Files.isDirectory(dir)) {
            return result;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path entry : stream) {
                String name = entry.getFileName() != null ? entry.getFileName().toString() : "";
                if (compiled.matcher(name).matches() && Files.isRegularFile(entry)) {
                    result.add(entry);
                }
            }
        } catch (IOException e) {
            // ignore unreadable directory
        }
        return result;
    }

    /** Whether a glob segment contains wildcard characters. */
    private static boolean containsGlob(String segment) {
        return segment.indexOf('*') >= 0 || segment.indexOf('?') >= 0 || segment.indexOf('[') >= 0;
    }

    /** Convert an fnmatch glob to a Java regex fragment (unanchored). */
    private static String globToRegexNoAnchor(String pattern) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            switch (c) {
                case '*' -> sb.append(".*");
                case '?' -> sb.append('.');
                case '[' -> sb.append('[');
                case ']' -> sb.append(']');
                default -> {
                    if ("\\.[]{}()*+-?^$|".indexOf(c) >= 0) {
                        sb.append('\\');
                    }
                    sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    /** Normalize a posix path like Python's {@code posixpath.normpath}. */
    private static String posixNormpath(String path) {
        String[] parts = path.split("/");
        java.util.Deque<String> stack = new java.util.ArrayDeque<>();
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            if (part.equals("..")) {
                if (!stack.isEmpty()) {
                    stack.pollLast();
                }
                continue;
            }
            stack.addLast(part);
        }
        return String.join("/", stack);
    }
}

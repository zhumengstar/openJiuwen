/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.web;

import com.openjiuwen.swarm.common.Paths;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Provides native and browser-based project-directory selection.
 *
 * <p>The service exposes directory names and paths only. It never follows a selected
 * symbolic link and never returns regular-file entries. By default the server user's
 * conventional {@code workspace} directory and the JiuwenSwarm managed workspace are
 * allowed. Windows and macOS expose the host filesystem roots so their browser fallback
 * can reach any directory permitted to the current operating-system user. Additional roots
 * may be declared through {@code JIUWENSWARM_WORKSPACE_ROOTS}, separated with the host
 * platform path separator.
 *
 * @since 0.2.5
 */
public final class WorkspaceDirectoryService {
    static final int MAX_DIRECTORY_ENTRIES = 500;

    private static final int MAX_DIRECTORY_NAME_LENGTH = 255;
    private static final Pattern WINDOWS_ABSOLUTE_PATH = Pattern.compile("^[A-Za-z]:[\\\\/].*");

    private final List<Path> allowedRoots;
    private final NativeDirectorySelector nativeSelector;

    /** Create the production service from the standard workspace roots and process environment. */
    public WorkspaceDirectoryService() {
        this(defaultRoots(), new SwingNativeDirectorySelector());
    }

    /**
     * Create a service with explicit roots.
     *
     * @param roots directories that the browser may traverse and select
     */
    public WorkspaceDirectoryService(List<Path> roots) {
        this(roots, NativeDirectorySelector.unsupported());
    }

    WorkspaceDirectoryService(List<Path> roots, NativeDirectorySelector nativeSelector) {
        if (roots == null || roots.isEmpty()) {
            throw new IllegalArgumentException("at least one workspace root is required");
        }
        Set<Path> canonical = new LinkedHashSet<>();
        for (Path root : roots) {
            canonical.add(canonicalDirectory(root, "WORKSPACE_ROOT_UNAVAILABLE"));
        }
        this.allowedRoots = canonical.stream()
                .filter(candidate -> canonical.stream()
                        .noneMatch(other -> !candidate.equals(other) && candidate.startsWith(other)))
                .sorted(Comparator.comparing(Path::toString))
                .toList();
        this.nativeSelector = Objects.requireNonNull(nativeSelector, "nativeSelector");
    }

    /**
     * List direct child directories without following symbolic links.
     *
     * @param requestedPath absolute directory path, or blank for the first allowed root
     * @param includeHidden whether dot-prefixed directories should be returned
     * @return browser-safe directory listing
     */
    public Map<String, Object> listDirectories(String requestedPath, boolean includeHidden) {
        Path directory = resolveExistingDirectory(requestedPath, true);
        List<Map<String, Object>> entries;
        boolean truncated;
        try (Stream<Path> children = Files.list(directory)) {
            List<Path> visible = children
                    .filter(child -> Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS))
                    .filter(child -> !Files.isSymbolicLink(child))
                    .filter(child -> includeHidden || !isHidden(child))
                    .sorted(Comparator.comparing(child -> child.getFileName().toString(),
                            String.CASE_INSENSITIVE_ORDER))
                    .limit(MAX_DIRECTORY_ENTRIES + 1L)
                    .toList();
            truncated = visible.size() > MAX_DIRECTORY_ENTRIES;
            entries = visible.stream().limit(MAX_DIRECTORY_ENTRIES)
                    .map(this::directoryEntry)
                    .toList();
        } catch (IOException | SecurityException error) {
            throw new DirectoryAccessException("DIRECTORY_LIST_FAILED", "directory cannot be listed", error);
        }
        Map<String, Object> result = basePayload(directory);
        result.put("entries", entries);
        result.put("truncated", truncated);
        return Map.copyOf(result);
    }

    /**
     * Create one direct child of an allowed directory.
     *
     * @param parentPath existing allowed parent directory
     * @param name one path segment used as the new directory name
     * @return the selected new directory and whether it was created by this call
     */
    public Map<String, Object> createDirectory(String parentPath, String name) {
        Path parent = resolveExistingDirectory(parentPath, false);
        String safeName = validateDirectoryName(name);
        Path target = parent.resolve(safeName).normalize();
        ensureContained(target);
        boolean created = false;
        try {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(target) || !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new DirectoryAccessException("DIRECTORY_EXISTS",
                            "a non-directory entry already uses that name");
                }
            } else {
                Files.createDirectory(target);
                created = true;
            }
            Path selected = resolveExistingDirectory(target.toString(), false);
            Map<String, Object> result = selectionPayload(selected);
            result.put("created", created);
            return Map.copyOf(result);
        } catch (DirectoryAccessException error) {
            throw error;
        } catch (IOException | SecurityException error) {
            throw new DirectoryAccessException("DIRECTORY_CREATE_FAILED", "directory cannot be created", error);
        }
    }

    /**
     * Validate and select an existing directory.
     *
     * @param requestedPath absolute directory path
     * @return canonical selected-directory payload
     */
    public Map<String, Object> selectDirectory(String requestedPath) {
        return Map.copyOf(selectionPayload(resolveExistingDirectory(requestedPath, false)));
    }

    /**
     * Open the host operating system's directory chooser.
     *
     * <p>The explicit user selection may be outside the server-browser roots. The selected
     * path is still canonicalized, must be an existing normal directory, and may not itself
     * be a symbolic link.
     *
     * @param initialDirectory preferred initial directory; invalid values fall back to the user home
     * @return asynchronous selection payload, including a successful cancellation response
     */
    public CompletableFuture<Map<String, Object>> selectDirectoryNative(String initialDirectory) {
        Path start = resolvePickerInitialDirectory(initialDirectory);
        return nativeSelector.select(start).thenApply(selected -> selected
                .map(path -> Map.copyOf(selectionPayload(canonicalSelectedDirectory(path))))
                .orElseGet(WorkspaceDirectoryService::cancelledSelectionPayload));
    }

    private Map<String, Object> basePayload(Path directory) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", directory.toString());
        result.put("name", fileName(directory));
        parentWithinAllowedRoot(directory).ifPresentOrElse(
                parent -> result.put("parent_path", parent.toString()),
                () -> result.put("parent_path", ""));
        result.put("roots", allowedRoots.stream().map(this::directoryEntry).toList());
        return result;
    }

    private Map<String, Object> selectionPayload(Path selected) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", selected.toString());
        result.put("name", fileName(selected));
        result.put("cancelled", false);
        return result;
    }

    private Map<String, Object> directoryEntry(Path directory) {
        return Map.of("name", fileName(directory), "path", directory.toString());
    }

    private Optional<Path> parentWithinAllowedRoot(Path directory) {
        Path containingRoot = containingRoot(directory);
        if (directory.equals(containingRoot)) {
            return Optional.empty();
        }
        Path parent = directory.getParent();
        return parent != null && parent.startsWith(containingRoot)
                ? Optional.of(parent) : Optional.empty();
    }

    private Path resolveExistingDirectory(String requestedPath, boolean allowBlank) {
        String value = requestedPath == null ? "" : requestedPath.strip();
        if (value.isEmpty()) {
            if (!allowBlank) {
                throw new DirectoryAccessException("BAD_REQUEST", "path is required");
            }
            return allowedRoots.get(0);
        }
        Path candidate;
        try {
            candidate = Path.of(value);
        } catch (RuntimeException error) {
            throw new DirectoryAccessException("BAD_REQUEST", "path is invalid", error);
        }
        if (!candidate.isAbsolute() && !WINDOWS_ABSOLUTE_PATH.matcher(value).matches()) {
            throw new DirectoryAccessException("BAD_REQUEST", "path must be absolute");
        }
        if (Files.isSymbolicLink(candidate)) {
            throw new DirectoryAccessException("SYMLINK_NOT_ALLOWED", "symbolic-link directories cannot be selected");
        }
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw new DirectoryAccessException("DIRECTORY_NOT_FOUND", "directory does not exist");
        }
        try {
            Path real = candidate.toRealPath();
            ensureContained(real);
            return real;
        } catch (IOException | SecurityException error) {
            throw new DirectoryAccessException("DIRECTORY_ACCESS_DENIED", "directory cannot be resolved", error);
        }
    }

    private void ensureContained(Path path) {
        containingRoot(path);
    }

    private Path containingRoot(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        return allowedRoots.stream().filter(normalized::startsWith)
                .max(Comparator.comparingInt(Path::getNameCount))
                .orElseThrow(() -> new DirectoryAccessException("PATH_OUTSIDE_ALLOWED_ROOTS",
                        "path is outside the configured workspace roots"));
    }

    private static String validateDirectoryName(String name) {
        String value = name == null ? "" : name.strip();
        if (value.isEmpty() || value.length() > MAX_DIRECTORY_NAME_LENGTH || ".".equals(value)
                || "..".equals(value) || value.indexOf('/') >= 0 || value.indexOf('\\') >= 0
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new DirectoryAccessException("BAD_REQUEST", "directory name must be one safe path segment");
        }
        return value;
    }

    private static boolean isHidden(Path path) {
        try {
            return path.getFileName().toString().startsWith(".") || Files.isHidden(path);
        } catch (IOException | SecurityException error) {
            return true;
        }
    }

    private static String fileName(Path path) {
        return path.getFileName() == null ? path.toString() : path.getFileName().toString();
    }

    private static Path canonicalDirectory(Path root, String errorCode) {
        if (root == null) {
            throw new DirectoryAccessException(errorCode, "workspace root is required");
        }
        try {
            Path normalized = root.toAbsolutePath().normalize();
            if (Files.isSymbolicLink(normalized) || !Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
                throw new DirectoryAccessException(errorCode, "workspace root is not a normal directory");
            }
            return normalized.toRealPath();
        } catch (IOException | SecurityException error) {
            throw new DirectoryAccessException(errorCode, "workspace root is unavailable", error);
        }
    }

    private static Path canonicalSelectedDirectory(Path selected) {
        if (selected == null) {
            throw new DirectoryAccessException("DIRECTORY_NOT_FOUND", "selected directory is unavailable");
        }
        Path normalized = selected.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(normalized)) {
            throw new DirectoryAccessException("SYMLINK_NOT_ALLOWED",
                    "symbolic-link directories cannot be selected");
        }
        if (!Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
            throw new DirectoryAccessException("DIRECTORY_NOT_FOUND", "selected directory does not exist");
        }
        try {
            return normalized.toRealPath();
        } catch (IOException | SecurityException error) {
            throw new DirectoryAccessException("DIRECTORY_ACCESS_DENIED",
                    "selected directory cannot be resolved", error);
        }
    }

    private static Path resolvePickerInitialDirectory(String requestedPath) {
        Path fallback = Paths.getUserHome().toAbsolutePath().normalize();
        if (requestedPath == null || requestedPath.isBlank()) {
            return fallback;
        }
        try {
            Path requested = Path.of(requestedPath.strip());
            if (Files.isDirectory(requested)) {
                return requested.toRealPath();
            }
        } catch (IOException | InvalidPathException | SecurityException ignored) {
            // Match the Python picker: an unusable initial directory falls back to the user home.
        }
        return fallback;
    }

    private static Map<String, Object> cancelledSelectionPayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("path", null);
        payload.put("cancelled", true);
        return Collections.unmodifiableMap(payload);
    }

    private static List<Path> defaultRoots() {
        Path conventionalWorkspace = Paths.getUserHome().resolve("workspace");
        Path managedWorkspace = ensureManagedWorkspace();
        File[] listedRoots = File.listRoots();
        List<Path> fileSystemRoots = listedRoots == null ? List.of()
                : Arrays.stream(listedRoots)
                        .map(File::toPath)
                        .filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                        .filter(path -> !Files.isSymbolicLink(path))
                        .toList();
        List<Path> roots = new ArrayList<>(platformRoots(System.getProperty("os.name", ""), fileSystemRoots,
                conventionalWorkspace, managedWorkspace));
        String configured = System.getenv("JIUWENSWARM_WORKSPACE_ROOTS");
        if (configured != null && !configured.isBlank()) {
            for (String value : configured.split(Pattern.quote(File.pathSeparator))) {
                if (!value.isBlank()) {
                    roots.add(Path.of(value.strip()));
                }
            }
        }
        return roots;
    }

    static List<Path> platformRoots(String operatingSystem, List<Path> fileSystemRoots,
            Path conventionalWorkspace, Path managedWorkspace) {
        String normalized = operatingSystem == null ? "" : operatingSystem.toLowerCase(Locale.ROOT);
        boolean exposeFileSystemRoots = normalized.startsWith("windows")
                || normalized.contains("mac") || normalized.contains("darwin");
        List<Path> roots = new ArrayList<>();
        if (exposeFileSystemRoots && fileSystemRoots != null && !fileSystemRoots.isEmpty()) {
            roots.addAll(fileSystemRoots);
        } else if (Files.isDirectory(conventionalWorkspace, LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(conventionalWorkspace)) {
            roots.add(conventionalWorkspace);
        }
        roots.add(managedWorkspace);
        return List.copyOf(roots);
    }

    private static Path ensureManagedWorkspace() {
        Path managedWorkspace = Paths.getAgentRootDir().resolve("workspace").toAbsolutePath().normalize();
        try {
            Files.createDirectories(managedWorkspace);
            return managedWorkspace;
        } catch (IOException | SecurityException error) {
            throw new DirectoryAccessException("WORKSPACE_ROOT_UNAVAILABLE",
                    "managed workspace root is unavailable", error);
        }
    }

    /** Stable RPC-facing failure containing a non-sensitive error code and message. */
    public static final class DirectoryAccessException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final String code;

        DirectoryAccessException(String code, String message) {
            super(message);
            this.code = code;
        }

        DirectoryAccessException(String code, String message, Throwable cause) {
            super(message, cause);
            this.code = code;
        }

        /** @return stable RPC error code */
        public String code() {
            return code;
        }
    }
}

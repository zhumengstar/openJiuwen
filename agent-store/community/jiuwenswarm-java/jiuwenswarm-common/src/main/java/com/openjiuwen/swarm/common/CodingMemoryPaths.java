package com.openjiuwen.swarm.common;

import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.regex.Pattern;

/**
 * Helpers for resolving project-scoped coding memory paths.
 *
 * <p>Mirrors {@code jiuwenswarm/common/coding_memory_paths.py}.
 */
public final class CodingMemoryPaths {

    public static final String DEFAULT_CODING_MEMORY_PROJECT = "default";
    public static final int CODING_MEMORY_PROJECT_HASH_LENGTH = 12;
    public static final int CODING_MEMORY_PROJECT_NAME_MAX_BYTES = 80;

    private static final Pattern INVALID_DIRECTORY_CHARS =
            Pattern.compile("[<>:\"/\\\\|?*\\x00-\\x1f]");

    private CodingMemoryPaths() {
    }

    /**
     * Return the canonical path used to isolate a project's coding memory.
     *
     * @param projectDir the raw project directory string
     * @return the normalized, NFC-canonicalized absolute path
     */
    private static String normalizeCodingMemoryProjectPath(String projectDir) {
        String expanded = expandUser(projectDir.strip());
        Path absolute = Path.of(expanded).toAbsolutePath().normalize();
        String canonical = absolute.toString();
        // Normalize case on Windows (normcase equivalent)
        String normalized = Normalizer.normalize(canonical, Normalizer.Form.NFC);
        return normalized;
    }

    /**
     * Return a readable, cross-platform-safe storage-directory prefix.
     *
     * @param projectName the raw project name
     * @return a sanitized name within the byte limit
     */
    private static String sanitizeCodingMemoryProjectName(String projectName) {
        String sanitized = INVALID_DIRECTORY_CHARS.matcher(projectName).replaceAll("_");
        sanitized = sanitized.strip();
        while (sanitized.endsWith(".") || sanitized.endsWith(" ")) {
            sanitized = sanitized.substring(0, sanitized.length() - 1);
        }
        byte[] encoded = sanitized.getBytes(StandardCharsets.UTF_8);
        if (encoded.length <= CODING_MEMORY_PROJECT_NAME_MAX_BYTES) {
            return sanitized;
        }
        // Truncate at byte boundary, then decode safely
        byte[] truncated = new byte[CODING_MEMORY_PROJECT_NAME_MAX_BYTES];
        System.arraycopy(encoded, 0, truncated, 0, CODING_MEMORY_PROJECT_NAME_MAX_BYTES);
        // Find last valid UTF-8 boundary
        int end = CODING_MEMORY_PROJECT_NAME_MAX_BYTES;
        while (end > 0 && (truncated[end - 1] & 0xC0) == 0x80) {
            end--;
        }
        if (end < CODING_MEMORY_PROJECT_NAME_MAX_BYTES && end > 0) {
            byte[] valid = new byte[end];
            System.arraycopy(truncated, 0, valid, 0, end);
            return new String(valid, StandardCharsets.UTF_8);
        }
        return new String(truncated, StandardCharsets.UTF_8);
    }

    /**
     * Return the path-isolated directory key used under {@code coding_memory/}.
     *
     * <p>The readable basename alone is not a sufficient project identity: unrelated
     * workspaces commonly share names such as {@code frontend} or {@code project}.
     * A hash of the canonical absolute path keeps repeated sessions for the same project
     * together while isolating same-named projects at different locations.
     *
     * @param projectDir the project directory, may be {@code null}
     * @return the project name with path hash suffix
     */
    public static String resolveCodingMemoryProjectName(String projectDir) {
        if (projectDir == null) {
            return DEFAULT_CODING_MEMORY_PROJECT;
        }
        String raw = projectDir.strip();
        if (raw.isEmpty()) {
            return DEFAULT_CODING_MEMORY_PROJECT;
        }
        String canonicalPath = normalizeCodingMemoryProjectPath(raw);
        String projectName = basename(canonicalPath);
        projectName = sanitizeCodingMemoryProjectName(projectName);
        if (projectName.isEmpty()) {
            projectName = "project";
        }
        String pathHash = sha256Hex(canonicalPath.getBytes(StandardCharsets.UTF_8))
                .substring(0, CODING_MEMORY_PROJECT_HASH_LENGTH);
        return projectName + "-" + pathHash;
    }

    /**
     * Resolve {@code <agent_workspace>/coding_memory/<project_name>-<path_hash>}.
     *
     * @param agentWorkspaceDir the agent workspace directory
     * @param projectDir        the project directory, may be {@code null}
     * @return the full path to the project's coding memory directory
     */
    public static String resolveProjectCodingMemoryDir(String agentWorkspaceDir, String projectDir) {
        String workspaceAbs = Path.of(agentWorkspaceDir).toAbsolutePath().normalize().toString();
        return workspaceAbs + "/" + "coding_memory" + "/" + resolveCodingMemoryProjectName(projectDir);
    }

    private static String basename(String path) {
        // Strip trailing separators, then extract the last segment
        String trimmed = path;
        while (trimmed.endsWith("/") || trimmed.endsWith("\\") || trimmed.endsWith(
                java.io.File.separator)) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        int lastSep = Math.max(
                Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\')),
                trimmed.lastIndexOf(java.io.File.separator)
        );
        if (lastSep >= 0) {
            return trimmed.substring(lastSep + 1);
        }
        return trimmed;
    }

    private static String expandUser(String path) {
        if (path.startsWith("~")) {
            String home = System.getProperty("user.home");
            if (path.equals("~")) {
                return home;
            }
            if (path.startsWith("~/") || path.startsWith("~\\")) {
                return home + path.substring(1);
            }
        }
        return path;
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }
}

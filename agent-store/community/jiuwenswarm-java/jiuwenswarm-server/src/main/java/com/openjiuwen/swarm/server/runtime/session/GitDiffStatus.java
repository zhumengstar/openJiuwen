/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.regex.Pattern;

/**
 * DiffStatusService — Web-facing diff-state aggregation.
 *
 * <p>Mirrors the data records + a few small helpers at the top of
 * Python's
 * {@code jiuwenswarm/server/runtime/session/git_diff_status.py}
 * (1,031 lines). The actual {@code DiffStatusService} class body
 * depends on
 * {@code jiuwenswarm.server.utils.diff_service.get_diff_service} which
 * is not in the Java port; the rest of the methods are left for
 * follow-up commits.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Helpers: migrated.</li>
 *   <li>Data records: migrated.</li>
 *   <li>{@code DiffStatusService} body: {@code blocked-by-implementation}.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class GitDiffStatus {

    private static final Logger LOG = LoggerFactory.getLogger(GitDiffStatus.class);

    /** Anything that is not a letter / digit / underscore / dot / dash collapses to '_'. */
    private static final Pattern UNSAFE_TEAM_PATH = Pattern.compile("[^A-Za-z0-9_.-]+");

    private GitDiffStatus() {
    }

    /**
     * Sanitize a value into one path segment for team-workspace paths.
     * Mirrors Python's {@code _safe_team_path_segment}.
     */
    public static String safeTeamPathSegment(String value) {
        return safeTeamPathSegment(value, "_");
    }

    public static String safeTeamPathSegment(String value, String fallback) {
        String normalized = UNSAFE_TEAM_PATH.matcher(String.valueOf(value == null ? "" : value).trim())
                .replaceAll("_");
        // Strip leading and trailing '.' / '_' / '-' separators so the
        // path does not start or end with a path-boundary char.
        int start = 0;
        int end = normalized.length();
        while (start < end) {
            char c = normalized.charAt(start);
            if (c != '.' && c != '_' && c != '-') {
                break;
            }
            start++;
        }
        while (end > start) {
            char c = normalized.charAt(end - 1);
            if (c != '.' && c != '_' && c != '-') {
                break;
            }
            end--;
        }
        normalized = normalized.substring(start, end);
        if (normalized.length() > 96) {
            normalized = normalized.substring(0, 96);
        }
        return normalized.isEmpty() ? fallback : normalized;
    }

    /**
     * Convert {@code file_path} to a path relative to {@code repo_root}
     * when possible. Returns the input unchanged when no root is
     * available. Mirrors Python's {@code _to_relative_path}.
     */
    public static String toRelativePath(String filePath, String repoRoot) {
        if (filePath == null || filePath.isEmpty() || repoRoot == null || repoRoot.isEmpty()) {
            return filePath == null ? "" : filePath;
        }
        try {
            java.nio.file.Path base = java.nio.file.Paths.get(repoRoot).toAbsolutePath().normalize();
            java.nio.file.Path full = java.nio.file.Paths.get(filePath).toAbsolutePath().normalize();
            return base.relativize(full).toString();
        } catch (Exception ex) {
            return filePath;
        }
    }

    // ==================== Data records ====================

    /** Numeric diff totals. Mirrors Python's {@code @dataclass DiffStats}. */
    public record DiffStats(int filesChanged, int insertions, int deletions) {
    }

    /** One diff hunk (a contiguous region of changes in one file). */
    public record DiffHunk(int oldStart, int oldLines, int newStart, int newLines,
                            String header, List<String> lines) {
    }

    /** One file entry in a diff (header + hunks). */
    public record DiffFileEntry(String path, String status, DiffStats stats,
                                  List<DiffHunk> hunks) {
    }

    /**
     * Per-turn diff summary. Mirrors Python's
     * {@code @dataclass DiffSummary}.
     */
    public record DiffSummary(String turnId, DiffStats stats, List<DiffFileEntry> files) {
    }

    /**
     * Per-turn snapshot for the Web side. Mirrors Python's
     * {@code @dataclass DiffTurnSummary}.
     */
    public record DiffTurnSummary(String turnId, long timestamp, DiffStats stats,
                                    List<DiffFileEntry> files) {
    }

    /**
     * Repo-level snapshot for one project. Mirrors Python's
     * {@code @dataclass DiffRepoInfo}.
     */
    public record DiffRepoInfo(String projectId, String projectDir, String branch,
                                 String upstream, int ahead, int behind,
                                 boolean dirty, boolean transientState) {
    }

    /**
     * Combined diff payload for one session. Mirrors Python's
     * {@code @dataclass ProjectGitDiffStatus}.
     */
    public record ProjectGitDiffStatus(String sessionId, List<DiffTurnSummary> turns,
                                          List<DiffRepoInfo> repos,
                                          boolean transientState) {
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Set;
import java.util.TreeMap;

/**
 * GitDiffWatcherRegistry — diff live-monitoring core logic.
 *
 * <p>Mirrors the constants + 3 data records + 4 small pure helpers
 * at the top of Python's
 * {@code jiuwenswarm/server/runtime/session/git_diff_watcher.py}
 * (1,310 lines). The actual {@link GitDiffWatcherRegistry} class
 * (1,100+ lines) depends on
 * {@code jiuwenswarm.server.runtime.agent_adapter.interface.JiuWenSwarm}
 * plus the asyncio event loop and the WebChannel broadcaster; the
 * Java port leaves that class for a follow-up commit because the
 * Python implementation is tightly coupled to the agent-core web
 * framework.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Constants: migrated.</li>
 *   <li>{@link #fingerprint(Object...)} helper: migrated.</li>
 *   <li>{@link #summaryFingerprint(Map)}, {@link #filesFingerprint(Map)},
 *       {@link #detailFingerprint(Map, Set)}: migrated.</li>
 *   <li>{@link #buildRevision(String, String)}: migrated.</li>
 *   <li>Data records: migrated.</li>
 *   <li>{@code GitDiffWatcherRegistry} body:
 *       {@code blocked-by-implementation}.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class GitDiffWatcher {

    private static final Logger LOG = LoggerFactory.getLogger(GitDiffWatcher.class);

    /** Default polling interval (s) for the summary layer. */
    public static final double POLL_INTERVAL_SEC = 2.0;

    /** Minimum debounce after {@code mark_dirty} before recompute. */
    public static final double DEBOUNCE_SEC = 0.3;

    /** Back-off interval after a git command failure. */
    public static final double ERROR_BACKOFF_SEC = 5.0;

    /**
     * Error codes that are non-retryable; the watcher should pause
     * when it sees one of these.
     */
    public static final Set<String> STRUCTURAL_ERROR_CODES = Set.of(
            "NOT_GIT_REPOSITORY",
            "PROJECT_DIR_MISSING");

    /** Threshold of consecutive push failures before the watcher self-cleans. */
    public static final int MAX_PUSH_FAILURES = 3;

    private GitDiffWatcher() {
    }

    /**
     * Compute a stable SHA-256 fingerprint over the concatenated string
     * forms of the inputs. Mirrors Python's module-level
     * {@code _fingerprint}.
     */
    public static String fingerprint(Object... parts) {
        if (parts == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Object p : parts) {
            sb.append(String.valueOf(p == null ? "" : p)).append('\n');
        }
        return sha256Hex(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Compute a fingerprint over a summary dict. The dict is
     * canonicalised via a {@link TreeMap} so the iteration order
     * is stable across JVMs.
     */
    public static String summaryFingerprint(java.util.Map<String, Object> summary) {
        if (summary == null) {
            return "";
        }
        return fingerprint(new TreeMap<>(summary));
    }

    /** Fingerprint over a files dict. */
    public static String filesFingerprint(java.util.Map<String, Object> files) {
        if (files == null) {
            return "";
        }
        return fingerprint(new TreeMap<>(files));
    }

    /**
     * Fingerprint over a files dict + the subscribed detail-file
     * set. The set is sorted before serialisation so the order
     * does not affect the digest.
     */
    public static String detailFingerprint(java.util.Map<String, Object> files, Set<String> detailFiles) {
        if (files == null) {
            return "";
        }
        java.util.TreeSet<String> sorted = detailFiles == null
                ? new java.util.TreeSet<>()
                : new java.util.TreeSet<>(detailFiles);
        return fingerprint(new TreeMap<>(files), sorted);
    }

    /**
     * Build a revision tag of the form {@code <prefix>.<short-sha>}.
     * Mirrors Python's {@code _build_revision}.
     */
    public static String buildRevision(String prefix, String fingerprint) {
        StringBuilder sb = new StringBuilder();
        sb.append(prefix == null ? "" : prefix);
        sb.append('.');
        sb.append(fingerprint == null ? "" : fingerprint);
        return sb.toString();
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException ex) {
            // SHA-256 is required by every JRE; this branch is unreachable
            // in practice. Return a best-effort hex dump so the watcher
            // does not silently fall back to a no-op fingerprint.
            LOG.warn("SHA-256 unavailable: {}", ex.getMessage());
            StringBuilder sb = new StringBuilder();
            for (byte b : data) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        }
    }

    // ==================== Data records ====================

    /** One diff-monitoring subscription. Mirrors Python's {@code GitDiffWatch}. */
    public record GitDiffWatch(String watchId, String projectId, String sessionId,
                                Object ws, String scope, String filesSource,
                                String detailSource, Set<String> detailFiles) {
    }

    /** Files-side state. Mirrors Python's {@code GitDiffFilesState}. */
    public record GitDiffFilesState(java.util.Map<String, Object> current,
                                       java.util.Map<String, Object> lastTurn) {
    }

    /** Detail-side state. Mirrors Python's {@code GitDiffDetailState}. */
    public record GitDiffDetailState(java.util.Map<String, Object> current,
                                       java.util.Map<String, Object> lastTurn,
                                       Set<String> detailFiles) {
    }
}

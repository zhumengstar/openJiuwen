/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.trajectory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Filesystem layout of the per-session trajectory databases.
 *
 * <p>Mirrors the Python swarm layout: one SQLite file per session below
 * {@code <root>/sessions/<2 hex of sha256(sessionId)>/<sha256(sessionId)>.sqlite3}.
 * The AgentServer process writes and the Gateway process reads the same files,
 * matching the shared data directory pattern used by {@code FileSessionStore}.</p>
 *
 * @since 0.2.5
 */
public final class TrajectoryPaths {

    /** Directory name below the workspace holding trajectory state. */
    public static final String TRACE_DIR_NAME = ".trace";

    private TrajectoryPaths() {
    }

    /**
     * Resolve the trajectory database root.
     *
     * @param configuredDbPath configured {@code db_path}; blank uses the default
     * @return the database root directory
     */
    public static Path databaseRoot(String configuredDbPath) {
        if (configuredDbPath != null && !configuredDbPath.isBlank()) {
            return Path.of(configuredDbPath);
        }
        return com.openjiuwen.swarm.common.Paths.getUserWorkspaceDir()
                .resolve(TRACE_DIR_NAME);
    }

    /**
     * Resolve the SQLite file of one session.
     *
     * @param root trajectory database root
     * @param sessionId session id
     * @return the session database path
     */
    public static Path sessionDatabase(Path root, String sessionId) {
        String digest = sha256Hex(sessionId);
        return root.resolve("sessions")
                .resolve(digest.substring(0, 2))
                .resolve(digest + ".sqlite3");
    }

    /**
     * Lower-case SHA-256 hex of a session id.
     *
     * @param sessionId session id
     * @return 64-character hex digest
     */
    public static String sha256Hex(String sessionId) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    digest.digest(sessionId.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 digest unavailable", ex);
        }
    }
}

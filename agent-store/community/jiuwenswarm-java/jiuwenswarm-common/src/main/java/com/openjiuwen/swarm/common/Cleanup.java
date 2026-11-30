package com.openjiuwen.swarm.common;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Periodic background cleanup for old session data and file_ops logs.
 *
 * <p>Mirrors {@code jiuwenswarm/common/cleanup.py}.
 *
 * <p>In Python, this module uses {@code asyncio.Event} and {@code loop.run_in_executor}.
 * In Java, we use a {@link ScheduledExecutorService} with virtual threads (Java 21)
 * to run the cleanup periodically, with a {@link AtomicBoolean} stop flag instead
 * of an {@code asyncio.Event}.
 */
public final class Cleanup {

    private static final Logger log = LoggerFactory.getLogger(Cleanup.class);

    public static final int DEFAULT_CLEANUP_PERIOD_DAYS = 30;
    public static final long RECURRING_CLEANUP_INTERVAL_S = 24 * 60 * 60; // 24 hours
    public static final long FIRST_CLEANUP_DELAY_S = 10 * 60; // 10 minutes
    public static final String AGENT_ID = "jiuwenswarm";

    private Cleanup() {
    }

    // ────────────────────────── Config ──────────────────────────

    /**
     * Return the cleanup retention period in days, from env or default.
     */
    public static int getCleanupPeriodDays() {
        String envVal = System.getenv("CLEANUP_PERIOD_DAYS");
        if (envVal != null && !envVal.isBlank()) {
            try {
                return Integer.parseInt(envVal.trim());
            } catch (NumberFormatException e) {
                // fall through to default
            }
        }
        return DEFAULT_CLEANUP_PERIOD_DAYS;
    }

    /**
     * Return the cutoff timestamp (epoch seconds) for cleanup.
     */
    public static long getCutoffTimestamp() {
        int days = getCleanupPeriodDays();
        return Instant.now().getEpochSecond() - (long) days * 24 * 60 * 60;
    }

    // ────────────────────────── Cleanup tasks ──────────────────────────

    /**
     * Clean up session directories older than the retention period.
     *
     * @return a map with {@code removed} and {@code errors} counts
     */
    public static Map<String, Integer> cleanupOldSessions() {
        long cutoff = getCutoffTimestamp();
        Path sessionsDir = Paths.getAgentSessionsDir();
        Map<String, Integer> result = new LinkedHashMap<>();
        result.put("removed", 0);
        result.put("errors", 0);

        if (!Files.isDirectory(sessionsDir)) {
            return result;
        }

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(sessionsDir)) {
            for (Path entry : stream) {
                if (!Files.isDirectory(entry)) {
                    continue;
                }
                try {
                    FileTime mtime = Files.getLastModifiedTime(entry);
                    if (mtime.toInstant().getEpochSecond() >= cutoff) {
                        continue;
                    }
                    deleteTree(entry);
                    result.merge("removed", 1, Integer::sum);
                    log.info("cleanup_old_sessions: removed {}", entry.getFileName());
                } catch (IOException e) {
                    result.merge("errors", 1, Integer::sum);
                }
            }
        } catch (IOException e) {
            result.merge("errors", 1, Integer::sum);
        }

        if (result.get("removed") > 0 || result.get("errors") > 0) {
            log.info("cleanup_old_sessions: removed={} errors={} cutoff_ts={}",
                    result.get("removed"), result.get("errors"), cutoff);
        }
        return result;
    }

    /**
     * Clean up file_ops log files whose corresponding session directory no longer exists.
     *
     * @return a map with {@code removed} and {@code errors} counts
     */
    public static Map<String, Integer> cleanupOrphanFileOps() {
        Path sessionsDir = Paths.getAgentSessionsDir();
        Set<String> existingSessions = new HashSet<>();

        if (Files.isDirectory(sessionsDir)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(sessionsDir)) {
                for (Path entry : stream) {
                    if (Files.isDirectory(entry)) {
                        existingSessions.add(entry.getFileName().toString());
                    }
                }
            } catch (IOException e) {
                // ignore — will treat all as orphaned
            }
        }

        Map<String, Integer> result = new LinkedHashMap<>();
        result.put("removed", 0);
        result.put("errors", 0);

        String prefix = "file_ops_" + AGENT_ID + "_";

        for (Path baseDir : new Path[]{Paths.getAgentWorkspaceDir(), Paths.getUserWorkspaceDir()}) {
            Path histDir = baseDir.resolve(".agent_history");
            if (!Files.isDirectory(histDir)) {
                continue;
            }
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(histDir)) {
                for (Path f : stream) {
                    if (!Files.isRegularFile(f)) {
                        continue;
                    }
                    String name = f.getFileName().toString();
                    if (!name.startsWith(prefix) || !name.endsWith(".json")) {
                        continue;
                    }
                    // Check if any existing session id appears in the filename
                    boolean orphaned = true;
                    for (String sid : existingSessions) {
                        if (name.contains(sid)) {
                            orphaned = false;
                            break;
                        }
                    }
                    if (!orphaned) {
                        continue;
                    }
                    try {
                        Files.deleteIfExists(f);
                        result.merge("removed", 1, Integer::sum);
                        log.info("cleanup_orphan_file_ops: removed {}", name);
                    } catch (IOException e) {
                        result.merge("errors", 1, Integer::sum);
                    }
                }
            } catch (IOException e) {
                // ignore this directory
            }
        }

        if (result.get("removed") > 0 || result.get("errors") > 0) {
            log.info("cleanup_orphan_file_ops: removed={} errors={}",
                    result.get("removed"), result.get("errors"));
        }
        return result;
    }

    /**
     * Run a single complete cleanup cycle (both tasks).
     */
    public static void runCleanup() {
        try {
            cleanupOldSessions();
        } catch (Exception e) {
            log.warn("cleanup_old_sessions failed", e);
        }
        try {
            cleanupOrphanFileOps();
        } catch (Exception e) {
            log.warn("cleanup_orphan_file_ops failed", e);
        }
    }

    // ────────────────────────── Background cleanup loop ──────────────────────────

    private static ScheduledExecutorService cleanupExecutor;
    private static ScheduledFuture<?> cleanupFuture;
    private static final AtomicBoolean started = new AtomicBoolean(false);

    /**
     * Start the background cleanup scheduler.
     *
     * <p>Uses a daemon-thread scheduled executor. The first cleanup runs after
     * {@link #FIRST_CLEANUP_DELAY_S} seconds; subsequent runs occur every
     * {@link #RECURRING_CLEANUP_INTERVAL_S} seconds.
     *
     * @param onFirstDone optional callback invoked after the first cleanup cycle
     * @return the scheduled future, or {@code null} if already started
     */
    public static synchronized ScheduledFuture<?> startBackgroundCleanup(Runnable onFirstDone) {
        if (!started.compareAndSet(false, true)) {
            return cleanupFuture;
        }
        cleanupExecutor = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
        log.info("background_cleanup: started (first_delay={}s, interval={}s, retention={}d)",
                FIRST_CLEANUP_DELAY_S, RECURRING_CLEANUP_INTERVAL_S, getCleanupPeriodDays());

        // First cleanup after delay
        cleanupFuture = cleanupExecutor.scheduleAtFixedRate(() -> {
            log.info("background_cleanup: starting cleanup cycle");
            try {
                runCleanup();
            } finally {
                if (onFirstDone != null) {
                    onFirstDone.run();
                }
            }
        }, FIRST_CLEANUP_DELAY_S, RECURRING_CLEANUP_INTERVAL_S, TimeUnit.SECONDS);

        return cleanupFuture;
    }

    /**
     * Start the background cleanup scheduler without a callback.
     */
    public static ScheduledFuture<?> startBackgroundCleanup() {
        return startBackgroundCleanup(null);
    }

    /**
     * Stop the background cleanup scheduler.
     */
    public static synchronized void stopBackgroundCleanup() {
        if (cleanupFuture != null) {
            cleanupFuture.cancel(false);
            cleanupFuture = null;
        }
        if (cleanupExecutor != null) {
            cleanupExecutor.shutdownNow();
            cleanupExecutor = null;
        }
        started.set(false);
    }

    // ────────────────────────── Helpers ──────────────────────────

    /**
     * Recursively delete a directory tree, ignoring errors.
     */
    private static void deleteTree(Path path) {
        try (var stream = Files.walk(path)) {
            stream.sorted(java.util.Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException e) {
                            // ignore
                        }
                    });
        } catch (IOException e) {
            // ignore — best effort
        }
    }
}

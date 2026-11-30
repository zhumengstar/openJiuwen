/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * General-purpose utilities not already covered by {@link Paths},
 * {@link SensitiveDataFilter}, {@link LoggingSetup}, {@link WorkspaceBootstrap},
 * or {@link LegacyMigration}. Mirrors the standalone helpers in
 * {@code jiuwenswarm/common/utils.py} that are not path/logging/migration
 * related.
 *
 * @since 0.3.0
 */
public final class Utils {
    private Utils() {
    }

    private static final Logger LOG = LoggerFactory.getLogger(Utils.class);

    // ---------- env_url ----------

    /**
     * Read an endpoint URL from the environment, falling back when blank.
     *
     * <p>{@code System.getenv(name, default)} would only fall back when the key
     * is absent. The shipped {@code .env} template declares endpoint overrides
     * as empty values ("leave blank to use official default URLs"), so a plain
     * {@code getenv} would hand back an empty URL. Treat unset and blank alike.
     */
    public static String envUrl(String name, String defaultValue) {
        String value = System.getenv(name);
        if (value != null) {
            value = value.strip();
            if (!value.isEmpty()) {
                return value;
            }
        }
        return defaultValue;
    }

    // ---------- resolve_git_branch ----------

    private static final Map<String, long[]> GIT_BRANCH_CACHE = new ConcurrentHashMap<>();
    private static final long GIT_BRANCH_TTL_NS = TimeUnit.SECONDS.toNanos(5);

    /**
     * Return the current git branch of {@code projectDir}, or the sentinel
     * {@code "HEAD"} when unavailable.
     *
     * <p>Results are cached per {@code projectDir} for 5 seconds to avoid
     * spawning git processes on every session.list / chat request. Aligns with
     * Claude Code: non-git directory / detached HEAD / any failure returns
     * {@code "HEAD"}.
     */
    public static String resolveGitBranch(String projectDir) {
        if (projectDir == null || projectDir.isBlank() || !Files.isDirectory(Path.of(projectDir))) {
            return "HEAD";
        }
        long now = System.nanoTime();
        long[] cached = GIT_BRANCH_CACHE.get(projectDir);
        if (cached != null && (now - cached[0]) < GIT_BRANCH_TTL_NS) {
            return new String(new char[(int) cached[1]]); // not used; fall through to real logic
        }
        String branch = resolveGitBranchUncached(projectDir);
        GIT_BRANCH_CACHE.put(projectDir, new long[]{now, branch.length()});
        return branch;
    }

    private static String resolveGitBranchUncached(String projectDir) {
        String branch = "HEAD";
        try {
            ProcessBuilder pb = new ProcessBuilder("git", "rev-parse", "--abbrev-ref", "HEAD");
            pb.directory(Path.of(projectDir).toFile());
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            boolean finished = proc.waitFor(5, TimeUnit.SECONDS);
            if (finished && proc.exitValue() == 0) {
                String output = new String(proc.getInputStream().readAllBytes()).strip();
                if (!output.isEmpty()) {
                    branch = output;
                }
            }
        } catch (Exception e) {
            branch = "HEAD";
        }
        return branch;
    }

    // ---------- wait_for_tcp_port ----------

    /**
     * Wait for a TCP port to reach the desired state with exponential backoff.
     *
     * @param host          target host
     * @param port          target port
     * @param timeoutSeconds total wall-clock timeout
     * @param maxAttempts   max connection attempts ({@code 0}=unlimited within timeout)
     * @param initialDelay  initial sleep interval (seconds)
     * @param maxDelay      max sleep interval cap (seconds)
     * @param connectTimeout per-attempt connect timeout (seconds)
     * @param targetState   {@code "connected"} or {@code "disconnected"}
     * @return {@code true} if the target state is reached within limits
     */
    public static boolean waitForTcpPort(
            String host, int port, double timeoutSeconds, int maxAttempts,
            double initialDelay, double maxDelay, double connectTimeout,
            String targetState) {
        long deadlineNanos = System.nanoTime() + (long) (timeoutSeconds * 1_000_000_000L);
        double delay = initialDelay;
        int attempt = 0;

        while (System.nanoTime() < deadlineNanos) {
            if (maxAttempts > 0 && attempt >= maxAttempts) {
                return false;
            }
            attempt++;
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port),
                        (int) (connectTimeout * 1000));
                if ("connected".equals(targetState)) {
                    return true;
                }
            } catch (IOException e) {
                if ("disconnected".equals(targetState)) {
                    return true;
                }
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0) {
                return false;
            }
            double sleepSec = Math.min(delay, remainingNanos / 1_000_000_000.0);
            try {
                Thread.sleep((long) (sleepSec * 1000));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
            delay = Math.min(delay * 2, maxDelay);
        }
        return false;
    }

    /** Convenience overload with defaults. */
    public static boolean waitForTcpPort(String host, int port, String targetState) {
        return waitForTcpPort(host, port, 15.0, 0, 0.1, 2.0, 1.0, targetState);
    }

    // ---------- wait_for_pid_exit ----------

    /**
     * Wait for a process to exit, with a timeout and warning on failure.
     *
     * @param pid       the process ID
     * @param timeoutSeconds wall-clock timeout
     */
    public static void waitForPidExit(long pid, double timeoutSeconds) {
        long deadlineNanos = System.nanoTime() + (long) (timeoutSeconds * 1_000_000_000L);
        // On Java, ProcessHandle is the portable way to check process liveness.
        try {
            ProcessHandle handle = ProcessHandle.of(pid).orElse(null);
            if (handle == null) {
                return;
            }
            while (System.nanoTime() < deadlineNanos) {
                if (!handle.isAlive()) {
                    return;
                }
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        } catch (Exception e) {
            // Best effort
        }
        LOG.warn("process {} did not exit within {} seconds", pid, timeoutSeconds);
    }

    /** Convenience overload with 60s default timeout. */
    public static void waitForPidExit(long pid) {
        waitForPidExit(pid, 60.0);
    }

    // ---------- mask_sensitive ----------

    /**
     * Mask sensitive data in arbitrary text. Delegates to
     * {@link SensitiveDataFilter#sanitize(String)}.
     */
    public static String maskSensitive(Object text) {
        if (text == null) {
            return "";
        }
        return SensitiveDataFilter.sanitize(String.valueOf(text));
    }

    // ---------- CopyDiffResult + TrackCopyDiff ----------

    /** Result of a copy operation with diff tracking. */
    public static final class CopyDiffResult {
        private final List<String> addedDirs;
        private final List<String> addedFiles;
        private final List<String> overwrittenFiles;

        public CopyDiffResult() {
            this(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        }

        public CopyDiffResult(List<String> addedDirs, List<String> addedFiles, List<String> overwrittenFiles) {
            this.addedDirs = addedDirs;
            this.addedFiles = addedFiles;
            this.overwrittenFiles = overwrittenFiles;
        }

        public List<String> getAddedDirs() {
            return addedDirs;
        }

        public List<String> getAddedFiles() {
            return addedFiles;
        }

        public List<String> getOverwrittenFiles() {
            return overwrittenFiles;
        }
    }

    /**
     * Context manager that tracks the file diff of a copy operation. Mirrors
     * Python's {@code TrackCopyDiff} context manager. In Java, use:
     * <pre>{@code
     * Utils.TrackCopyDiff diff = new Utils.TrackCopyDiff(destDir);
     * diff.enter();
     * try {
     *     // do copy
     * } finally {
     *     diff.exit();
     * }
     * }</pre>
     */
    public static final class TrackCopyDiff {
        private final Path dest;
        private final boolean overwrite;
        private final boolean fileMode;
        private final Map<String, Long> beforeFiles = new LinkedHashMap<>();
        private final CopyDiffResult diff;

        public TrackCopyDiff(Path dest, CopyDiffResult cumulative, boolean isFile, boolean overwrite) {
            this.dest = dest;
            this.overwrite = overwrite;
            this.fileMode = isFile;
            this.diff = cumulative != null ? cumulative : new CopyDiffResult();
        }

        public TrackCopyDiff(Path dest) {
            this(dest, null, false, false);
        }

        /** Snapshot the destination before the copy. Call before the operation. */
        public void enter() {
            if (overwrite) {
                return;
            }
            if (fileMode) {
                if (Files.isRegularFile(dest)) {
                    try {
                        beforeFiles.put("", Files.getLastModifiedTime(dest).toMillis());
                    } catch (IOException e) {
                        // ignore
                    }
                }
                return;
            }
            // Directory mode: walk and record file mtimes
            if (Files.isDirectory(dest)) {
                try {
                    Files.walkFileTree(dest, new FileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            try {
                                beforeFiles.put(file.toString(),
                                        Files.getLastModifiedTime(file).toMillis());
                            } catch (IOException e) {
                                // ignore
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException exc) {
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                            return FileVisitResult.CONTINUE;
                        }
                    });
                } catch (IOException e) {
                    // ignore
                }
            }
        }

        /** Compare the destination after the copy and update the diff result. */
        public void exit() {
            if (overwrite) {
                return;
            }
            if (fileMode) {
                if (Files.isRegularFile(dest)) {
                    try {
                        long mtime = Files.getLastModifiedTime(dest).toMillis();
                        if (!beforeFiles.containsKey("")) {
                            diff.getAddedFiles().add(dest.toString());
                        } else if (mtime != beforeFiles.get("")) {
                            diff.getOverwrittenFiles().add(dest.toString());
                        }
                    } catch (IOException e) {
                        // ignore
                    }
                }
                return;
            }
            // Directory mode: walk and compare
            if (Files.isDirectory(dest)) {
                List<String> newFiles = new ArrayList<>();
                List<String> overwritten = new ArrayList<>();
                TreeSet<String> addedDirs = new TreeSet<>();

                try {
                    Files.walkFileTree(dest, new FileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            try {
                                String fp = file.toString();
                                long mtime = Files.getLastModifiedTime(file).toMillis();
                                if (!beforeFiles.containsKey(fp)) {
                                    newFiles.add(fp);
                                    addedDirs.add(file.getParent().toString());
                                } else if (mtime != beforeFiles.get(fp)) {
                                    overwritten.add(fp);
                                }
                            } catch (IOException e) {
                                // ignore
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException exc) {
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                            return FileVisitResult.CONTINUE;
                        }
                    });
                } catch (IOException e) {
                    // ignore
                }

                // Merge into cumulative result
                TreeSet<String> mergedDirs = new TreeSet<>(diff.getAddedDirs());
                mergedDirs.addAll(addedDirs);
                diff.getAddedDirs().clear();
                diff.getAddedDirs().addAll(mergedDirs);

                TreeSet<String> mergedFiles = new TreeSet<>(diff.getAddedFiles());
                mergedFiles.addAll(newFiles);
                diff.getAddedFiles().clear();
                diff.getAddedFiles().addAll(mergedFiles);

                TreeSet<String> mergedOver = new TreeSet<>(diff.getOverwrittenFiles());
                mergedOver.addAll(overwritten);
                diff.getOverwrittenFiles().clear();
                diff.getOverwrittenFiles().addAll(mergedOver);
            }
        }

        public CopyDiffResult getDiff() {
            return diff;
        }
    }

    /**
     * Print a file-change summary for a copy diff result. Mirrors Python's
     * {@code _print_diff_summary}. When {@code overwrite} is true, nothing is
     * printed (the entire workspace was force-cleaned).
     *
     * @param diffResult the cumulative diff result
     * @param overwrite  whether overwrite mode was used
     */
    public static void printDiffSummary(CopyDiffResult diffResult, boolean overwrite) {
        if (overwrite) {
            return;
        }
        int totalFiles = diffResult.getAddedFiles().size() + diffResult.getOverwrittenFiles().size();
        if (totalFiles == 0) {
            System.out.println("[jiuwenswarm-init] 初始化完成：工作区已就绪，无新文件需创建 / Init complete: workspace ready, no new files needed");
            return;
        }
        System.out.println("[jiuwenswarm-init] 初始化完成，文件变更如下：/ Init complete, file changes:");
        if (!diffResult.getAddedFiles().isEmpty()) {
            System.out.println("  新增文件 / New files: " + diffResult.getAddedFiles().size());
            int shown = 0;
            for (String f : diffResult.getAddedFiles()) {
                if (shown >= 10) {
                    break;
                }
                System.out.println("    + " + f);
                shown++;
            }
            int remaining = diffResult.getAddedFiles().size() - 10;
            if (remaining > 0) {
                System.out.println("    ...等 " + remaining + " 个 / ...and " + remaining + " more");
            }
        }
        if (!diffResult.getOverwrittenFiles().isEmpty()) {
            System.out.println("  更新文件 / Updated files: " + diffResult.getOverwrittenFiles().size());
            int shown = 0;
            for (String f : diffResult.getOverwrittenFiles()) {
                if (shown >= 10) {
                    break;
                }
                System.out.println("    ~ " + f);
                shown++;
            }
            int remaining = diffResult.getOverwrittenFiles().size() - 10;
            if (remaining > 0) {
                System.out.println("    ...等 " + remaining + " 个 / ...and " + remaining + " more");
            }
        }
    }
}

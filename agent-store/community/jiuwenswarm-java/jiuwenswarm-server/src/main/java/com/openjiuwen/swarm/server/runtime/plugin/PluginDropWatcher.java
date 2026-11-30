/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.plugin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Watches the plugin drop directory ({@code <pluginsDir>/bundled/}) and
 * auto-replaces the running plugin when a new JAR finishes copying.
 *
 * <p>Motivation: the operator-facing contract is "drop a new JAR into
 * {@code plugins/bundled/}"; requiring a manual E2A {@code plugins.reload}
 * call on top of that is an unusable hidden step. This watcher closes the
 * gap: the E2A method remains available for WebUI/scripted callers, but a
 * plain file drop alone is sufficient.
 *
 * <p>Copy-completion detection: a newly-created {@code .jar} file is only
 * processed after its size has been stable for one quiet period; the probe
 * restarts whenever the size keeps changing. This avoids loading a
 * half-copied JAR.
 *
 * <p>Failure isolation: a rejected replacement (unknown id, invalid JAR,
 * activation failure with rollback) is logged at WARN and the file is
 * left in place for diagnosis — the watcher never retries it unless the
 * file is touched again.
 *
 * <p>Security: the file is handed to {@link PluginReloadService#reload}
 * by plain file name only, so all path/symlink validation and manifest
 * probing stay inside the existing service boundary.
 *
 * @since 0.2.5
 */
public final class PluginDropWatcher implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(PluginDropWatcher.class);

    /** How long a dropped JAR's size must stay unchanged before it is processed. */
    static final long QUIET_PERIOD_MILLIS = 1500;

    /** Interval between two size probes. */
    static final long PROBE_INTERVAL_MILLIS = 500;

    private final PluginReloadService reloadService;
    private final Path watchDir;
    private final WatchService watchService;
    private final Thread watcherThread;
    private volatile boolean running = true;

    /**
     * Create and start the watcher.
     *
     * @param reloadService the reload service driving the replacement
     * @throws IllegalStateException if the watch service cannot be created
     *         or the drop directory cannot be created/watched
     */
    public PluginDropWatcher(PluginReloadService reloadService) {
        this.reloadService = reloadService;
        this.watchDir = reloadService.dropDir().toAbsolutePath().normalize();
        try {
            Files.createDirectories(watchDir);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create plugin drop directory: " + watchDir, e);
        }
        try {
            this.watchService = FileSystems.getDefault().newWatchService();
            watchDir.register(watchService, StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot watch plugin drop directory: " + watchDir, e);
        }
        this.watcherThread = new Thread(this::run, "plugin-drop-watcher");
        this.watcherThread.setDaemon(true);
        this.watcherThread.start();
        LOG.info("Plugin drop watcher started on {}", watchDir);
    }

    private void run() {
        try {
            while (running) {
                WatchKey key;
                try {
                    key = watchService.poll(1, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (key == null) {
                    continue;
                }
                for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                        LOG.warn("Plugin drop watcher: event overflow; rescanning directory");
                        processSettledJars();
                        continue;
                    }
                    if (event.context() instanceof Path fileName
                            && fileName.toString().endsWith(".jar")) {
                        processWhenStable(fileName.toString());
                    }
                }
                if (!key.reset()) {
                    LOG.warn("Plugin drop watcher: directory no longer accessible: {}", watchDir);
                    return;
                }
            }
        } finally {
            try {
                watchService.close();
            } catch (IOException e) {
                LOG.debug("Plugin drop watcher: error closing watch service: {}", e.getMessage());
            }
        }
    }

    /**
     * Wait until the file's size is stable for one quiet period, then
     * drive the replacement via the reload service. Errors are logged,
     * never propagated to the watcher loop. Runs on the watcher thread,
     * which serializes drops by design (a second JAR waits until the
     * first replacement — including its single-flight lock — finishes).
     */
    private void processWhenStable(String jarFileName) {
        try {
            Path candidate = watchDir.resolve(jarFileName).normalize();
            if (!candidate.startsWith(watchDir) || !Files.isRegularFile(candidate)) {
                return;
            }
            long lastSize = -1;
            long lastChange = System.currentTimeMillis();
            while (running) {
                Thread.sleep(PROBE_INTERVAL_MILLIS);
                long size = Files.size(candidate);
                if (size != lastSize) {
                    lastSize = size;
                    lastChange = System.currentTimeMillis();
                    continue;
                }
                if (System.currentTimeMillis() - lastChange >= QUIET_PERIOD_MILLIS) {
                    break;
                }
            }
            if (!running) {
                return;
            }
            LOG.info("Plugin drop watcher: new JAR detected and stable: {}", jarFileName);
            Map<String, Object> result = reloadService.applyDrop(jarFileName);
            LOG.info("Plugin drop watcher: reload result for {}: {}", jarFileName,
                    result.get("status"));
            String status = String.valueOf(result.get("status"));
            if (!"REPLACED".equals(status) && !"INSTALLED".equals(status)) {
                LOG.warn("Plugin drop watcher: change not applied for {} ({}); "
                        + "file left in place for diagnosis: {}", jarFileName,
                        status, result.get("diagnostic"));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            LOG.error("Plugin drop watcher: failed to process {}: {}", jarFileName,
                    e.getMessage(), e);
        }
    }

    /** Rescan the whole directory for already-settled JARs (overflow recovery). */
    private void processSettledJars() {
        try (var stream = Files.list(watchDir)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .forEach(p -> processWhenStable(p.getFileName().toString()));
        } catch (IOException e) {
            LOG.warn("Plugin drop watcher: rescan failed: {}", e.getMessage());
        }
    }

    @Override
    public void close() {
        running = false;
        watcherThread.interrupt();
        try {
            watcherThread.join(TimeUnit.SECONDS.toMillis(5));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        LOG.info("Plugin drop watcher stopped");
    }
}

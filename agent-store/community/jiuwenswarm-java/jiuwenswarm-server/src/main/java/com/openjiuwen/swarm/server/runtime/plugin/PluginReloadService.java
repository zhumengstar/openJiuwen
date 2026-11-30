/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.plugin;

import com.openjiuwen.swarm.plugin.host.PluginHost;
import com.openjiuwen.swarm.plugin.spi.PluginReplaceReport;
import com.openjiuwen.swarm.server.runtime.agent.ReloadableAgentHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Server-side driver for the E2A {@code plugins.reload} admin method.
 *
 * <p>Flow: validate the new JAR under {@code <dataDir>/plugins/bundled/}
 * (path confined, {@code .jar} suffix only, no symlink) →
 * {@link PluginHost#replacePlugin(Path)} (dispose old plugin fiber, move
 * the new JAR into the user plugins area, load + activate the new one,
 * with rollback on activation failure) → on REPLACED, rebuild the agent
 * via {@link ReloadableAgentHandler} so the swapped model factory takes
 * effect for new requests.
 *
 * <p>The new JAR is looked up in the {@code bundled} sub-directory, the
 * same directory the operator drops replacement JARs into; the file name
 * may differ from the currently-loaded JAR's (replacement is keyed by the
 * manifest {@code id}, not the file name). The old JAR is never
 * overwritten — a bundled old JAR stays in place and is superseded by the
 * promoted user-area JAR at every subsequent start, and a user-area old
 * JAR is renamed to {@code .bak} before the new one is staged.
 *
 * <p>Security: the jar file name is the only user-controlled input; it is
 * validated against traversal, symlink, and suffix rules and resolved
 * inside the bundled directory before any state change.
 *
 * @since 0.2.5
 */
public final class PluginReloadService {

    private static final Logger LOG = LoggerFactory.getLogger(PluginReloadService.class);

    /**
     * Directory under the plugins dir where the operator drops new plugin
     * JARs. Reuses the bundled sub-directory per the unified drop-zone
     * design: bundled extraction only overwrites files that also exist in
     * the resource JAR, so an operator-dropped JAR with a different file
     * name survives restarts untouched.
     */
    public static final String NEW_JAR_SUBDIR = PluginHost.BUNDLED_PLUGINS_SUBDIR;

    private final PluginHost pluginHost;
    private final ReloadableAgentHandler reloadableHandler;
    private PluginDropWatcher dropWatcher;

    public PluginReloadService(PluginHost pluginHost, ReloadableAgentHandler reloadableHandler) {
        this.pluginHost = Objects.requireNonNull(pluginHost, "pluginHost");
        this.reloadableHandler = Objects.requireNonNull(reloadableHandler, "reloadableHandler");
    }

    /**
     * Start watching the drop directory so a plain file copy triggers the
     * replacement automatically (no E2A call needed). Idempotent; failures
     * are logged and leave the manual E2A path working.
     */
    public synchronized void startDropWatcher() {
        if (dropWatcher != null) {
            return;
        }
        try {
            dropWatcher = new PluginDropWatcher(this);
        } catch (RuntimeException e) {
            LOG.warn("Plugin drop watcher failed to start; automatic reload on file drop "
                    + "is disabled (E2A plugins.reload remains available): {}", e.getMessage());
        }
    }

    /** Stop the drop watcher if running. Safe to call multiple times. */
    public synchronized void stopDropWatcher() {
        if (dropWatcher != null) {
            dropWatcher.close();
            dropWatcher = null;
        }
    }

    /** The plugins directory used by the host. */
    public Path pluginsDir() {
        return pluginHost.pluginsDir();
    }

    /**
     * The directory the operator drops new plugin JARs into
     * ({@code <pluginsDir>/bundled/}). May not exist yet.
     */
    public Path dropDir() {
        return pluginHost.pluginsDir().resolve(NEW_JAR_SUBDIR);
    }

    /**
     * Replace the plugin identified by the new JAR's manifest id.
     *
     * @param jarFileName file name inside {@code <pluginsDir>/bundled/}
     * @return a wire-ready result map
     */
    public Map<String, Object> reload(String jarFileName) {
        Path staged = resolveStagedJar(jarFileName);
        PluginReplaceReport report = pluginHost.replacePlugin(staged);
        return buildWireAndMaybeRebuild(report, "reload");
    }

    /**
     * Install a brand-new plugin JAR at runtime. Rejects with a
     * {@code REJECTED} status if a plugin with the new JAR's manifest
     * id is already loaded; use {@link #reload(String)} in that case.
     *
     * @param jarFileName file name inside {@code <pluginsDir>/bundled/}
     * @return a wire-ready result map
     */
    public Map<String, Object> install(String jarFileName) {
        Path staged = resolveStagedJar(jarFileName);
        PluginReplaceReport report = pluginHost.installPlugin(staged);
        return buildWireAndMaybeRebuild(report, "install");
    }

    /**
     * Drop-zone entry point used by {@link PluginDropWatcher}: probes
     * the new JAR's manifest id and routes to {@link #install(String)}
     * when no plugin with that id is loaded, or to {@link #reload(String)}
     * when a plugin with that id is already running. Rejected-for-other-
     * reasons and {@code FAILED_UNRECOVERABLE} outcomes surface as-is so
     * the watcher can log the diagnostic.
     *
     * @param jarFileName file name inside {@code <pluginsDir>/bundled/}
     * @return a wire-ready result map
     */
    public Map<String, Object> applyDrop(String jarFileName) {
        Path staged = resolveStagedJar(jarFileName);
        PluginReplaceReport report = pluginHost.installPlugin(staged);
        if (report.status() == PluginReplaceReport.Status.INSTALLED) {
            return buildWireAndMaybeRebuild(report, "install");
        }
        if (report.status() == PluginReplaceReport.Status.REJECTED
                && report.pluginId() != null
                && pluginHost.jarLoader()
                        .map(loader -> loader.findById(report.pluginId()) != null)
                        .orElse(false)) {
            LOG.info("plugins.applyDrop: id {} already loaded; falling back to replace",
                    report.pluginId());
            return reload(jarFileName);
        }
        return buildWireAndMaybeRebuild(report, "install");
    }

    private Map<String, Object> buildWireAndMaybeRebuild(PluginReplaceReport report, String operation) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", report.status().name());
        result.put("plugin_id", report.pluginId());
        if (report.oldVersion() != null) {
            result.put("old_version", report.oldVersion());
        }
        if (report.newVersion() != null) {
            result.put("new_version", report.newVersion());
        }
        result.put("provides", report.provides());
        if (report.diagnostic() != null && !report.diagnostic().isEmpty()) {
            result.put("diagnostic", report.diagnostic());
        }
        boolean success = report.status() == PluginReplaceReport.Status.REPLACED
                || report.status() == PluginReplaceReport.Status.INSTALLED;
        if (success) {
            int generation = reloadableHandler.rebuild();
            result.put("agent_generation", generation);
            LOG.info("plugins.{}: plugin {} {} and agent rebuilt to generation {}",
                    operation, report.pluginId(),
                    report.status() == PluginReplaceReport.Status.INSTALLED ? "installed" : "replaced",
                    generation);
        } else {
            LOG.warn("plugins.{}: plugin change not applied (status={}, diagnostic={})",
                    operation, report.status(), report.diagnostic());
        }
        return result;
    }

    /**
     * Resolve and validate a new JAR file name against the bundled drop
     * directory. Throws {@link IllegalArgumentException} for any invalid
     * input (the E2A layer maps it to BAD_REQUEST).
     */
    private Path resolveStagedJar(String jarFileName) {
        if (jarFileName == null || jarFileName.isBlank()) {
            throw new IllegalArgumentException("jar_file_name is required");
        }
        if (jarFileName.contains("/") || jarFileName.contains("\\")
                || jarFileName.contains("..") || jarFileName.startsWith(".")) {
            throw new IllegalArgumentException("jar_file_name must be a plain file name");
        }
        if (!jarFileName.endsWith(".jar")) {
            throw new IllegalArgumentException("jar_file_name must end with .jar");
        }
        Path dropDir = pluginHost.pluginsDir().resolve(NEW_JAR_SUBDIR).toAbsolutePath().normalize();
        Path staged = dropDir.resolve(jarFileName).normalize();
        if (!staged.startsWith(dropDir)) {
            throw new IllegalArgumentException("jar_file_name escapes the bundled directory");
        }
        if (Files.isSymbolicLink(staged) || !Files.isRegularFile(staged)) {
            throw new IllegalArgumentException("new JAR not found in plugins/bundled/: "
                    + jarFileName);
        }
        try {
            // Re-check the real path after symlink resolution for defense in depth.
            if (!staged.toRealPath().startsWith(dropDir.toRealPath())) {
                throw new IllegalArgumentException("jar_file_name escapes the bundled directory");
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("new JAR not resolvable: " + jarFileName);
        }
        return staged;
    }
}

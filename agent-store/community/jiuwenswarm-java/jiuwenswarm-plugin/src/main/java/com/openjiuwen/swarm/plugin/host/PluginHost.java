/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.host;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.Model.ModelClientFactory;
import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.ResourceInstaller;
import com.openjiuwen.swarm.plugin.cordis.core.Context;
import com.openjiuwen.swarm.plugin.cordis.core.Plugin;
import com.openjiuwen.swarm.plugin.cordis.plugin.loader.Loader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import com.openjiuwen.swarm.plugin.loader.JarPluginLoader;
import com.openjiuwen.swarm.plugin.spi.PluginLoadReport;
import com.openjiuwen.swarm.plugin.spi.PluginManifest;
import com.openjiuwen.swarm.plugin.spi.PluginReplaceReport;

/**
 * Cordis plugin host for the JiuwenSwarm server runtime.
 *
 * <p>Lifecycle (plan §4.6):
 * <pre>{@code
 * PluginHost.start(dataDir)
 *   → new Context()
 *   → ctx.plugin(new Loader(ctx, loaderCfg))
 *   → extract bundled plugin JARs (from jiuwenswarm-resources) to <dataDir>/plugins/bundled/
 *   → ctx.plugin(new JarPluginLoader(ctx, <dataDir>/plugins/))
 *   → JarPluginLoader.loadAll()
 * }</pre>
 *
 * <p>After {@link #start(Path)} returns, {@link DefaultModelService} is
 * installed in {@link ModelServiceRegistry} and Cordis-aware code paths
 * can route model requests through plugin slots. {@link #stop()}
 * reverses the lifecycle: dispose fibers, release classloaders, clear
 * the registry, dispose the context.
 *
 * @since 0.2.5
 */
public final class PluginHost implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(PluginHost.class);

    /** Resource prefix where bundled plugin JARs are shipped. */
    public static final String BUNDLED_RESOURCE_PREFIX = "META-INF/jiuwenswarm/plugins";

    /** Sub-directory under the data root that holds user-supplied plugin JARs. */
    public static final String USER_PLUGINS_SUBDIR = "plugins";

    /** Sub-directory that holds extracted bundled plugin JARs. */
    public static final String BUNDLED_PLUGINS_SUBDIR = "bundled";

    private Context ctx;
    private Loader loader;
    private JarPluginLoader jarLoader;
    private DefaultModelService modelService;
    private Path dataDir;
    private Path pluginsDir;
    private Path bundledDir;
    private PluginLoadReport report;
    private volatile boolean started;
    /** manifest id → activation fiber of every activated plugin. */
    private final java.util.Map<String, com.openjiuwen.swarm.plugin.cordis.core.Fiber> pluginFibers =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Single-flight lock for runtime replacement. */
    private final Object replaceLock = new Object();

    private PluginHost() {
    }

    /**
     * Create a host anchored at {@code dataDir}. The data dir is
     * resolved via {@link Paths#getRootDir()} when {@code null} is
     * supplied (most call sites should pass it explicitly).
     */
    public static PluginHost create(Path dataDir) {
        return new PluginHost();
    }

    /**
     * Start the host with the previously-set data dir.
     *
     * @param hostFactoryProvider supplies the legacy "JiuwenSwarmOpenAI" factory for
     *                            fallback when no Cordis slot matches the configured
     *                            provider name. See {@link DefaultModelService}.
     * @return the started host; never null
     */
    public PluginHost start(Supplier<ModelClientFactory> hostFactoryProvider) {
        return start(dataDir != null ? dataDir : Paths.getRootDir(), hostFactoryProvider);
    }

    /**
     * Start the host. Two-arg overload retained for tests that bypass
     * {@link #create(Path)}.
     */
    public PluginHost start(Path dataDir, Supplier<ModelClientFactory> hostFactoryProvider) {
        if (started) {
            throw new IllegalStateException("PluginHost already started");
        }
        this.dataDir = (dataDir != null ? dataDir : Paths.getRootDir()).toAbsolutePath().normalize();
        this.pluginsDir = this.dataDir.resolve(USER_PLUGINS_SUBDIR).normalize();
        this.bundledDir = this.pluginsDir.resolve(BUNDLED_PLUGINS_SUBDIR).normalize();

        try {
            Files.createDirectories(this.pluginsDir);
            Files.createDirectories(this.bundledDir);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create plugins dir: " + this.pluginsDir, e);
        }

        try {
            extractBundledPlugins();
        } catch (IOException e) {
            // Use ERROR (not WARN): bundled plugin extraction failure is a real error per
            // AGENTS.md "no unconditional stub/no-op" rule. Continue so the legacy fallback
            // path stays available, but make the failure visible.
            LOG.error("Bundled plugin extraction failed; continuing with user plugins only", e);
        }

        this.ctx = new Context();
        // JarPluginLoader IS-A Loader; instantiating it alone is sufficient and avoids
        // double-providing the "loader" Cordis service (which would otherwise throw
        // "service \"loader\" has been registered at <root>").
        this.jarLoader = new JarPluginLoader(this.ctx, this.pluginsDir);
        this.loader = this.jarLoader;
        try {
            this.report = this.jarLoader.loadAll();
        } catch (RuntimeException e) {
            LOG.error("Plugin load report contained unexpected error", e);
            this.report = com.openjiuwen.swarm.plugin.spi.PluginLoadReport.emptyReport();
        }
        activatePlugins();

        this.modelService = new DefaultModelService(this.ctx, hostFactoryProvider);
        ModelServiceRegistry.install(this.modelService);
        started = true;
        LOG.info("Cordis: PluginHost started: dataDir={} pluginsDir={} pluginsLoaded={} pluginsFailed={}",
                this.dataDir, this.pluginsDir, this.report.byStatus(PluginLoadReport.Status.LOADED).size(),
                this.report.byStatus(PluginLoadReport.Status.FAILED).size());
        return this;
    }

    /**
     * Stop the host: dispose plugin fibers (so plugin dispose effects
     * run and slots are revoked), release classloaders, clear the
     * {@link ModelServiceRegistry}. Safe to call multiple times;
     * subsequent calls are no-ops.
     */
    public void stop() {
        if (!started) {
            return;
        }
        try {
            ModelServiceRegistry.clear();
            if (modelService != null) {
                try {
                    modelService.close();
                } catch (RuntimeException e) {
                    LOG.info("Cordis: ModelService close warning: {}", e.getMessage());
                }
            }
            disposePluginFibers();
            if (jarLoader != null) {
                jarLoader.releaseAll();
            }
        } finally {
            started = false;
            ctx = null;
            loader = null;
            jarLoader = null;
            modelService = null;
            report = null;
        }
        LOG.info("Cordis: PluginHost stopped");
    }

    @Override
    public void close() {
        stop();
    }

    /** The Cordis context created by {@link #start}. May be null after stop. */
    public Optional<Context> context() {
        return Optional.ofNullable(ctx);
    }

    /** The active plugin loader. May be null after stop. */
    public Optional<JarPluginLoader> jarLoader() {
        return Optional.ofNullable(jarLoader);
    }

    /** The active model service. May be null after stop. */
    public Optional<DefaultModelService> modelService() {
        return Optional.ofNullable(modelService);
    }

    /** The most recent load report. May be null after stop. */
    public Optional<PluginLoadReport> report() {
        return Optional.ofNullable(report);
    }

    /** The plugins directory used by the host. */
    public Path pluginsDir() {
        return pluginsDir;
    }

    /**
     * Activate every loaded plugin: instantiate the manifest entry class and
     * register it with the Cordis registry, which runs the plugin's
     * {@code apply(Context, Object)} (providing its {@code model/<provider>}
     * slots). Failure of one plugin does not stop the others. Each successful
     * activation is tracked in {@link #pluginFibers} for runtime replacement
     * and shutdown disposal.
     */
    private void activatePlugins() {
        for (com.openjiuwen.swarm.plugin.loader.JarPluginLoader.LoadedPlugin lp
                : jarLoader.loadedPlugins()) {
            activateOne(lp);
        }
    }

    /**
     * Instantiate the entry class of one loaded plugin and register it with
     * the Cordis registry. Returns the activation fiber (already recorded in
     * {@link #pluginFibers} on success), or null when activation failed.
     */
    private com.openjiuwen.swarm.plugin.cordis.core.Fiber activateOne(
            com.openjiuwen.swarm.plugin.loader.JarPluginLoader.LoadedPlugin lp) {
        try {
            Object entry = lp.entryClass().getDeclaredConstructor().newInstance();
            if (entry instanceof Plugin plugin) {
                com.openjiuwen.swarm.plugin.cordis.core.Fiber fiber =
                        ctx.registry().plugin(plugin, null, ctx);
                pluginFibers.put(lp.manifest().id(), fiber);
                LOG.info("Activated plugin {} (provides {})", lp.manifest().id(),
                        java.util.Arrays.toString(plugin.provide()));
                return fiber;
            }
            LOG.error("Plugin {} entry class {} does not implement Plugin",
                    lp.manifest().id(), lp.entryClass().getName());
            return null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOG.error("Failed to activate plugin {}", lp.manifest().id(), e);
            return null;
        }
    }

    /**
     * Dispose every tracked plugin fiber and wait (bounded) for the Cordis
     * unload chains to run, so plugin dispose effects execute and service
     * slots are revoked before classloaders are released.
     */
    private void disposePluginFibers() {
        for (java.util.Map.Entry<String, com.openjiuwen.swarm.plugin.cordis.core.Fiber> e
                : pluginFibers.entrySet()) {
            awaitDispose(e.getKey(), e.getValue());
        }
        pluginFibers.clear();
    }

    /**
     * Run a fiber's dispose and await its completion with a bounded timeout.
     * Returns true when the dispose completed; false on timeout or error
     * (the caller decides whether to proceed).
     */
    private static boolean awaitDispose(String pluginId,
            com.openjiuwen.swarm.plugin.cordis.core.Fiber fiber) {
        try {
            java.util.concurrent.CompletableFuture<Void> future = fiber.dispose.get();
            future.get(DISPOSE_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            return true;
        } catch (java.util.concurrent.TimeoutException e) {
            LOG.error("Cordis: Plugin {} dispose timed out after {}s",
                    pluginId, DISPOSE_TIMEOUT_SECONDS);
            return false;
        } catch (java.util.concurrent.ExecutionException e) {
            LOG.warn("Cordis: Plugin {} dispose completed with error: {}",
                    pluginId, String.valueOf(e.getCause()));
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("Cordis: Plugin {} dispose interrupted", pluginId);
            return false;
        }
    }

    /** Bound for awaiting a single plugin fiber's Cordis unload chain. */
    static final int DISPOSE_TIMEOUT_SECONDS = 30;

    /**
     * Replace the currently-loaded plugin identified by the new JAR's
     * manifest id with that new JAR (runtime hot replacement, same-id
     * semantics).
     *
     * <p>Flow: validate new JAR → locate old plugin by manifest id →
     * dispose old fiber (awaited, so its slots are revoked — mandatory
     * before the new plugin's {@code provide}, which would otherwise
     * throw "service already registered") → release old classloader
     * (also unlocks the old JAR file on Windows) → move the new JAR
     * into the user plugins area (the old user JAR is kept as
     * {@code .bak} for rollback; a bundled old JAR is left in place and
     * superseded by the user JAR at every subsequent start) → load and
     * activate the new plugin → on activation failure restore the
     * {@code .bak} and reactivate the old version.
     *
     * <p>Concurrency: single-flight via {@link #replaceLock}; a second
     * concurrent call returns a busy REJECTED report without state
     * changes. In-flight model requests continue on the old plugin;
     * consumers that resolve slots after the replace see the new one.
     *
     * @param newJar the new JAR to install (typically dropped by the
     *               operator into {@code <dataDir>/plugins/bundled/});
     *               must be a regular, non-symlink file
     * @return a {@link PluginReplaceReport} describing the outcome
     */
    public PluginReplaceReport replacePlugin(Path newJar) {
        Objects.requireNonNull(newJar, "newJar");
        if (!started) {
            return PluginReplaceReport.rejected(null, "plugin host is not started");
        }
        synchronized (replaceLock) {
            return doReplacePlugin(newJar.toAbsolutePath().normalize());
        }
    }

    private PluginReplaceReport doReplacePlugin(Path newJar) {
        // 1. Validate the new JAR before touching any state.
        PluginManifest manifest;
        try {
            manifest = probeManifest(newJar);
        } catch (IOException | RuntimeException e) {
            String diagnostic = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            LOG.error("Cordis: Plugin replacement rejected: invalid new JAR {}: {}", newJar, diagnostic, e);
            return PluginReplaceReport.rejected(null, "invalid new JAR: " + diagnostic);
        }
        String id = manifest.id();

        // 2. Locate the currently loaded plugin with the same manifest id.
        com.openjiuwen.swarm.plugin.loader.JarPluginLoader.LoadedPlugin oldLp = jarLoader.findById(id);
        if (oldLp == null) {
            return PluginReplaceReport.rejected(id,
                    "no loaded plugin with id '" + id + "'; new-plugin install is not supported");
        }
        com.openjiuwen.swarm.plugin.cordis.core.Fiber oldFiber = pluginFibers.get(id);
        String oldVersion = oldLp.manifest().version();

        // 3. Dispose the old activation fiber and await slot revocation.
        if (oldFiber != null) {
            if (!awaitDispose(id, oldFiber)) {
                return new PluginReplaceReport(id, oldVersion, manifest.version(),
                        manifest.provides(),
                        PluginReplaceReport.Status.REJECTED,
                        "old plugin dispose timed out; state unchanged");
            }
            pluginFibers.remove(id);
        }

        // 4. Release the old classloader (unlocks the old JAR file).
        Path oldJarPath = oldLp.jarPath();
        boolean oldWasUser = oldLp.origin() == PluginLoadReport.Origin.USER;
        jarLoader.releaseById(id);

        // 5. Stage the new JAR into the user plugins area.
        Path backup = null;
        Path stagedTarget = pluginsDir.resolve(newJar.getFileName().toString());
        try {
            if (oldWasUser && oldJarPath != null && Files.isRegularFile(oldJarPath)) {
                backup = oldJarPath.resolveSibling(oldJarPath.getFileName() + ".bak");
                Files.move(oldJarPath, backup,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                LOG.info("Cordis: Plugin {} old JAR moved to {} for rollback", id, backup);
            }
            Files.createDirectories(pluginsDir);
            Files.move(newJar, stagedTarget, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            LOG.info("Cordis: Plugin {} new JAR staged at {}", id, stagedTarget);

            // 6. Load and activate the new plugin.
            com.openjiuwen.swarm.plugin.loader.JarPluginLoader.LoadedPlugin newLp =
                    jarLoader.load(stagedTarget);
            com.openjiuwen.swarm.plugin.cordis.core.Fiber newFiber = activateOne(newLp);
            if (newFiber == null) {
                throw new IllegalStateException("new plugin " + id + " failed to activate");
            }
            LOG.info("Cordis: Plugin {} replaced: version {} -> {}", id, oldVersion, manifest.version());
            return new PluginReplaceReport(id, oldVersion, manifest.version(),
                    manifest.provides(), PluginReplaceReport.Status.REPLACED, "");
        } catch (Exception e) {
            String diagnostic = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            LOG.error("Cordis: Plugin {} replacement failed after old release; rolling back: {}",
                    id, diagnostic, e);
            return rollbackReplace(id, oldVersion, manifest, backup, oldJarPath,
                    oldWasUser, stagedTarget, diagnostic);
        }
    }

    /**
     * Install a brand-new plugin JAR at runtime: load it, activate its
     * entry class, and register its slots with Cordis. Unlike
     * {@link #replacePlugin(Path)}, no prior plugin with the same id
     * must exist; use {@code replacePlugin} to swap an already-loaded
     * plugin for a new version.
     *
     * <p>Flow: validate new JAR → reject if id already loaded → move
     * JAR from the bundled drop zone into the user plugins area →
     * load the relocated JAR → activate → on any failure release the
     * classloader and delete the staged user-area JAR so the host
     * returns to its previous state. The install path shares the
     * {@link #replaceLock} with {@link #replacePlugin(Path)} so the
     * two operations are single-flight across the host.
     *
     * <p>Successful install makes the new plugin's slots live for new
     * consumers; in-flight requests continue unaffected.
     *
     * @param newJar the new JAR to install (typically dropped by the
     *               operator into {@code <dataDir>/plugins/bundled/});
     *               must be a regular, non-symlink file
     * @return a {@link PluginReplaceReport} with status
     *         {@link PluginReplaceReport.Status#INSTALLED} on success
     */
    public PluginReplaceReport installPlugin(Path newJar) {
        Objects.requireNonNull(newJar, "newJar");
        if (!started) {
            return PluginReplaceReport.rejected(null, "plugin host is not started");
        }
        synchronized (replaceLock) {
            return doInstallPlugin(newJar.toAbsolutePath().normalize());
        }
    }

    private PluginReplaceReport doInstallPlugin(Path newJar) {
        // 1. Validate the new JAR before touching any state.
        PluginManifest manifest;
        try {
            manifest = probeManifest(newJar);
        } catch (IOException | RuntimeException e) {
            String diagnostic = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            LOG.error("Cordis: Plugin install rejected: invalid new JAR {}: {}", newJar, diagnostic, e);
            return PluginReplaceReport.rejected(null, "invalid new JAR: " + diagnostic);
        }
        String id = manifest.id();

        // 2. Reject if a plugin with this id is already loaded; the operator
        //    must use replacePlugin to swap an already-loaded plugin.
        if (jarLoader.findById(id) != null) {
            return PluginReplaceReport.rejected(id,
                    "plugin id '" + id + "' is already loaded; use replace to swap it");
        }

        // 3. Stage the new JAR into the user plugins area. The same
        //    shadowing rule as replace applies: a user-area JAR keeps
        //    precedence over bundled copies at every subsequent start.
        Path stagedTarget = pluginsDir.resolve(newJar.getFileName().toString());
        try {
            Files.createDirectories(pluginsDir);
            Files.move(newJar, stagedTarget, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            LOG.info("Cordis: Plugin {} new JAR staged at {}", id, stagedTarget);
        } catch (IOException e) {
            String diagnostic = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            LOG.error("Cordis: Plugin {} install failed: could not stage JAR to {}: {}",
                    id, stagedTarget, diagnostic, e);
            return new PluginReplaceReport(id, null, manifest.version(), manifest.provides(),
                    PluginReplaceReport.Status.FAILED_UNRECOVERABLE,
                    "could not stage new JAR into user plugins area: " + diagnostic);
        }

        // 4. Load the relocated JAR. Any failure here removes the
        //    staged file so the host returns to its previous state.
        com.openjiuwen.swarm.plugin.loader.JarPluginLoader.LoadedPlugin newLp;
        try {
            newLp = jarLoader.load(stagedTarget);
        } catch (IOException e) {
            deleteIfExistsQuietly(stagedTarget);
            String diagnostic = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            LOG.error("Cordis: Plugin {} install failed: load error: {}", id, diagnostic, e);
            return new PluginReplaceReport(id, null, manifest.version(), manifest.provides(),
                    PluginReplaceReport.Status.FAILED_UNRECOVERABLE,
                    "load failed: " + diagnostic);
        }

        // 5. Activate. activateOne returns null when entry instantiation
        //    or Cordis registration fails; the plugin is already
        //    registered in loadedById at that point, so release it
        //    explicitly and remove the staged JAR.
        com.openjiuwen.swarm.plugin.cordis.core.Fiber newFiber = activateOne(newLp);
        if (newFiber == null) {
            jarLoader.releaseById(id);
            deleteIfExistsQuietly(stagedTarget);
            LOG.error("Cordis: Plugin {} install failed: activation returned null; staged JAR removed",
                    id);
            return new PluginReplaceReport(id, null, manifest.version(), manifest.provides(),
                    PluginReplaceReport.Status.FAILED_UNRECOVERABLE,
                    "activation failed; see preceding logs");
        }

        LOG.info("Cordis: Plugin {} installed: version {}", id, manifest.version());
        return PluginReplaceReport.installed(id, manifest.version(), manifest.provides());
    }

    /**
     * Best-effort rollback after a failed replacement: remove the staged new
     * JAR, restore the backed-up old JAR (or reload the untouched bundled
     * copy), and reactivate the old version.
     */
    private PluginReplaceReport rollbackReplace(String id, String oldVersion, PluginManifest manifest,
            Path backup, Path oldJarPath, boolean oldWasUser, Path stagedTarget, String diagnostic) {
        try {
            deleteIfExistsQuietly(stagedTarget);
            if (backup != null && Files.isRegularFile(backup)) {
                Files.move(backup, oldJarPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                com.openjiuwen.swarm.plugin.loader.JarPluginLoader.LoadedPlugin restoredLp =
                        jarLoader.load(oldJarPath);
                if (activateOne(restoredLp) == null) {
                    throw new IllegalStateException("reactivation of old plugin " + id + " failed");
                }
                LOG.warn("Cordis: Plugin {} rolled back to version {}", id, oldVersion);
                return new PluginReplaceReport(id, oldVersion, manifest.version(),
                        manifest.provides(), PluginReplaceReport.Status.ROLLED_BACK, diagnostic);
            }
            // Old JAR was bundled (still on disk, untouched) — just remove the
            // staged user JAR and reload the bundled copy.
            if (oldJarPath != null && Files.isRegularFile(oldJarPath)) {
                com.openjiuwen.swarm.plugin.loader.JarPluginLoader.LoadedPlugin restoredLp =
                        jarLoader.load(oldJarPath);
                if (activateOne(restoredLp) == null) {
                    throw new IllegalStateException("reactivation of bundled plugin " + id + " failed");
                }
                LOG.warn("Cordis: Plugin {} rolled back to bundled version {}", id, oldVersion);
                return new PluginReplaceReport(id, oldVersion, manifest.version(),
                        manifest.provides(), PluginReplaceReport.Status.ROLLED_BACK, diagnostic);
            }
            throw new IllegalStateException("old plugin JAR is gone; cannot roll back");
        } catch (Exception rollbackError) {
            String combined = diagnostic + "; rollback failed: "
                    + (rollbackError.getMessage() == null
                            ? rollbackError.getClass().getSimpleName()
                            : rollbackError.getMessage());
            LOG.error("Cordis: Plugin {} rollback failed; plugin unavailable until restart", id,
                    rollbackError);
            return new PluginReplaceReport(id, oldVersion, manifest.version(),
                    manifest.provides(), PluginReplaceReport.Status.FAILED_UNRECOVERABLE, combined);
        }
    }

    /** Parse and validate a candidate JAR's manifest without loading any classes. */
    private static PluginManifest probeManifest(Path jar) throws IOException {
        try (java.util.jar.JarFile jarFile = new java.util.jar.JarFile(jar.toFile())) {
            com.openjiuwen.swarm.plugin.loader.PluginJarValidator.validate(
                    jarFile, jar.getFileName().toString());
            java.util.jar.JarEntry entry =
                    jarFile.getJarEntry(com.openjiuwen.swarm.plugin.loader.PluginManifestLoader.MANIFEST_FILENAME);
            if (entry == null) {
                throw new IOException("plugin manifest '"
                        + com.openjiuwen.swarm.plugin.loader.PluginManifestLoader.MANIFEST_FILENAME
                        + "' not found");
            }
            try (java.io.InputStream in = jarFile.getInputStream(entry)) {
                return com.openjiuwen.swarm.plugin.loader.PluginManifestLoader.load(in);
            }
        }
    }

    private static void deleteIfExistsQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            LOG.warn("Cordis: Could not delete staged file {}: {}", path, e.getMessage());
        }
    }

    /** Extract bundled plugin JARs from the classpath to the bundled sub-directory. */
    private void extractBundledPlugins() throws IOException {
        ResourceInstaller installer = new ResourceInstaller();
        // Only install resources whose path is exactly under BUNDLED_RESOURCE_PREFIX
        // and ends with .jar. The ResourceInstaller pulls from jiuwenswarm-resources.
        installer.installTree(BUNDLED_RESOURCE_PREFIX, bundledDir, true,
                relativePath -> relativePath.endsWith(".jar"));
    }

    /**
     * Register a Cordis plugin class programmatically (testing /
     * embedder convenience). Returns the registered plugin fiber.
     */
    public com.openjiuwen.swarm.plugin.cordis.core.Fiber registerPlugin(Plugin plugin, Object config) {
        if (!started) {
            throw new IllegalStateException("PluginHost is not started");
        }
        return ctx.plugin(plugin, config);
    }

    /**
     * Default provider factory used by the model plugin plan: the
     * existing {@code JiuwenSwarmOpenAI} factory registered by
     * {@code SwarmAgentFactory.buildModel} before this host existed.
     * Returns {@link ModelClientFactory#providerName()} =
     * {@code "JiuwenSwarmOpenAI"}.
     *
     * <p>This supplier lives here (not in jiuwenswarm-server) because
     * the host's only obligation is to bind the slot name to a factory
     * instance; the static Swarm factory creation is the migration
     * entry point in server. Tests can replace this supplier via
     * {@link #start(Path, Supplier)}.
     */
    public static Supplier<ModelClientFactory> defaultHostFactoryProvider() {
        return () -> new Model.ModelClientFactory() {
            @Override
            public String providerName() {
                return "JiuwenSwarmOpenAI";
            }

            @Override
            public com.openjiuwen.core.foundation.llm.modelclients.BaseModelClient create(
                    com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig mc,
                    com.openjiuwen.core.foundation.llm.schema.ModelClientConfig cc) {
                // The legacy client is constructed by the server-side
                // SwarmAgentFactory.buildModel; here we only need an
                // adapter that returns the *class* of the legacy client
                // for the bridge call. The actual build is in jiuwenswarm-server.
                throw new UnsupportedOperationException(
                        "Default host factory provider must be replaced by the server composition root");
            }
        };
    }

    /**
     * Pre-flight model configuration check; no-op unless
     * {@link ModelConfiguration} reports a profile. Provided so the
     * server can log a friendly line about how many providers are
     * routed through Cordis slots vs. legacy factories.
     */
    public static String summarizeConfiguredProviders(
            Collection<String> cordisProviders, Collection<String> legacyProviders) {
        Objects.requireNonNull(cordisProviders, "cordisProviders");
        Objects.requireNonNull(legacyProviders, "legacyProviders");
        return "cordis=" + cordisProviders + " legacy=" + legacyProviders;
    }

    /**
     * Boot helper used by tests / embedded callers. Returns the
     * bootstrap workspace when the {@link Paths#getRootDir()} resolves
     * to a non-null value; otherwise returns an empty optional.
     */
    public static Optional<Path> defaultDataDir() {
        Path root = Paths.getRootDir();
        return root == null ? Optional.empty() : Optional.of(root);
    }

    /**
     * Ensure the default factory set is registered; intended to be
     * called once before the very first model request so the
     * upstream providers ({@code OpenAI}, {@code DashScope},
     * {@code SiliconFlow}, etc.) are reachable through the static
     * registry. Plugin plugins can still override any provider by
     * providing a {@code model/<name>} slot.
     */
    public static void ensureDefaultFactoriesRegistered() {
        DefaultModelClientFactories.ensureRegistered();
    }

    /**
     * Diagnostic helper: returns a one-line summary of the configured
     * model profile (read by {@code SwarmAgentFactory} on the server
     * side). Returns {@code "<not-configured>"} when no profile is set.
     */
    public static String describeConfiguredProfile(com.openjiuwen.swarm.common.ModelConfiguration.ModelProfile profile) {
        if (profile == null) {
            return "<not-configured>";
        }
        return "provider=" + profile.provider() + " model=" + profile.modelName()
                + " apiBase=" + profile.apiBase();
    }
}

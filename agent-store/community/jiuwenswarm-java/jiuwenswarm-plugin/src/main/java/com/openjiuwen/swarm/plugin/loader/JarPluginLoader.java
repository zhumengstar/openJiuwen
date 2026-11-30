/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.loader;

import com.openjiuwen.swarm.plugin.cordis.core.Context;
import com.openjiuwen.swarm.plugin.cordis.plugin.loader.EntryTree;
import com.openjiuwen.swarm.plugin.cordis.plugin.loader.Loader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Objects;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import com.openjiuwen.swarm.plugin.spi.PluginLoadReport;
import com.openjiuwen.swarm.plugin.spi.PluginManifest;

/**
 * Cordis {@link Loader} subclass that resolves plugin entries by loading
 * plugin JARs from a directory. Replaces the JVM-stubbed
 * {@code EntryTree.doImport} with a directory walk: each
 * {@code <name>.jar} under {@code pluginsDir} becomes addressable by
 * {@code name}, validated against the {@code plugin.yaml} manifest, and
 * loaded via a per-plugin {@link PluginClassLoader}.
 *
 * <p>Failure isolation: a malformed JAR or manifest yields a
 * {@link PluginLoadReport.Entry} with status {@code FAILED}; other
 * plugins continue to load. The exception is never thrown past
 * {@link #loadAll()} so a single bad plugin cannot break startup.
 *
 * <p>Lifecycle semantics (plan §5.3): the loader returns
 * {@code Class} instances; the Cordis registry
 * ({@code RegistryService.plugin(plugin, config, ctx)}) instantiates
 * the entry class via {@link PluginClassLoader}. On Cordis
 * {@code RegistryService.delete(plugin)} the host calls
 * {@link #release(String)} which closes the per-plugin classloader.
 *
 * @since 0.2.5
 */
public final class JarPluginLoader extends Loader implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(JarPluginLoader.class);

    private final Path pluginsDir;
    private final java.util.Map<String, LoadedPlugin> loaded = new java.util.LinkedHashMap<>();
    private final java.util.Map<String, LoadedPlugin> loadedById = new java.util.LinkedHashMap<>();
    private final List<PluginLoadReport.Entry> reportEntries = new ArrayList<>();
    private PluginLoadReport lastReport = PluginLoadReport.emptyReport();

    public JarPluginLoader(Context ctx, Path pluginsDir) {
        super(ctx);
        this.pluginsDir = Objects.requireNonNull(pluginsDir, "pluginsDir").toAbsolutePath().normalize();
    }

    /** Directory containing plugin JARs (read-only after construction). */
    public Path pluginsDir() {
        return pluginsDir;
    }

    /**
     * Walk {@code pluginsDir} and load every plugin whose manifest is
     * valid. Returns a deterministic {@link PluginLoadReport}.
     *
     * <p>The directory is created if missing — no plugins is a valid
     * outcome. Loading is synchronous and ordered by JAR filename so the
     * report is stable across runs.
     *
     * <p>De-duplication by manifest id: when a user-supplied JAR and a
     * bundled JAR declare the same {@code plugin.yaml} {@code id}, the
     * user JAR wins and the bundled copy is skipped (logged). This makes
     * a runtime replacement of a bundled plugin persistent across
     * restarts: {@code extractBundledPlugins} re-extracts the bundled
     * copy at every start, but the user-area JAR with the same id keeps
     * precedence.
     */
    public PluginLoadReport loadAll() {
        reportEntries.clear();
        loaded.clear();
        loadedById.clear();
        LOG.info("Cordis: Loading plugins from directory {}", pluginsDir);
        if (!Files.exists(pluginsDir)) {
            try {
                Files.createDirectories(pluginsDir);
                LOG.info("Cordis: Created missing plugins directory {}", pluginsDir);
            } catch (IOException e) {
                LOG.warn("Cordis: Could not create plugins directory {}: {}", pluginsDir, e.getMessage());
                lastReport = new PluginLoadReport(List.of());
                return lastReport;
            }
        }
        List<Path> jars = listPluginJars(pluginsDir);
        Path bundled = pluginsDir.resolve("bundled");
        if (Files.isDirectory(bundled)) {
            jars.addAll(listPluginJars(bundled));
        }
        LOG.info("Cordis: Found {} plugin JAR(s) under {} (including bundled subdirectory)", jars.size(), pluginsDir);
        for (Path jar : jars) {
            String name = deriveName(jar);
            LOG.debug("Cordis: Loading plugin JAR {} as {}", jar, name);
            if (loaded.containsKey(name)) {
                LOG.warn("Cordis: Skipping duplicate plugin JAR filename {} (already loaded)", jar);
                continue;
            }
            try {
                LoadedPlugin lp = loadOne(jar);
                LoadedPlugin prior = loadedById.get(lp.manifest.id());
                if (prior != null && isBundledJar(jar)) {
                    LOG.info("Cordis: Skipping bundled plugin JAR {} (id={} superseded by user JAR {})",
                            jar, lp.manifest.id(), prior.manifest().id());
                    closeQuietly(lp);
                    continue;
                }
                if (prior != null) {
                    // Two user JARs claiming the same manifest id: keep the first
                    // (deterministic by filename sort) and fail the report entry
                    // for the second so the conflict is visible.
                    LOG.warn("Cordis: Duplicate plugin id {} in {} (already provided by {}); skipping",
                            lp.manifest.id(), jar, prior.manifest().id());
                    reportEntries.add(new PluginLoadReport.Entry(lp.manifest.id(),
                            PluginLoadReport.Status.FAILED, PluginLoadReport.Origin.USER,
                            "duplicate plugin id: " + lp.manifest.id()));
                    closeQuietly(lp);
                    continue;
                }
                loaded.put(name, lp);
                loadedById.put(lp.manifest.id(), lp);
                reportEntries.add(new PluginLoadReport.Entry(lp.manifest.id(),
                        PluginLoadReport.Status.LOADED, lp.origin, ""));
                LOG.info("Cordis: Loaded plugin {} from {} ({})", lp.manifest.id(), jar, lp.origin);
            } catch (Exception e) {
                String diagnostic = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                reportEntries.add(new PluginLoadReport.Entry(name,
                        PluginLoadReport.Status.FAILED, PluginLoadReport.Origin.USER, diagnostic));
                LOG.error("Cordis: Failed to load plugin {} from {}: {}", name, jar, diagnostic, e);
            }
        }
        lastReport = new PluginLoadReport(new ArrayList<>(reportEntries));
        LOG.info("Cordis: Plugin loading finished: {} total, {} loaded, {} failed",
                reportEntries.size(),
                reportEntries.stream().filter(e -> e.status() == PluginLoadReport.Status.LOADED).count(),
                reportEntries.stream().filter(e -> e.status() == PluginLoadReport.Status.FAILED).count());
        return lastReport;
    }

    /**
     * Load a single plugin JAR at runtime. The JAR must not already be
     * loaded under its filename-derived name or its manifest id; the
     * replace flow in {@code PluginHost} releases the previous entry
     * before calling this.
     *
     * @return the loaded plugin
     * @throws IOException on invalid JAR, manifest, or entry class
     */
    public synchronized LoadedPlugin load(Path jar) throws IOException {
        Objects.requireNonNull(jar, "jar");
        Path normalized = jar.toAbsolutePath().normalize();
        String name = deriveName(normalized);
        if (loaded.containsKey(name)) {
            throw new IOException("plugin JAR already loaded under name '" + name + "': " + normalized);
        }
        LoadedPlugin lp = loadOne(normalized);
        LoadedPlugin prior = loadedById.get(lp.manifest.id());
        if (prior != null) {
            closeQuietly(lp);
            throw new IOException("plugin id '" + lp.manifest.id()
                    + "' already loaded from another JAR; release it first");
        }
        loaded.put(name, lp);
        loadedById.put(lp.manifest.id(), lp);
        reportEntries.add(new PluginLoadReport.Entry(lp.manifest.id(),
                PluginLoadReport.Status.LOADED, lp.origin, ""));
        LOG.info("Cordis: Loaded plugin {} from {} ({})", lp.manifest.id(), normalized, lp.origin);
        return lp;
    }

    /** The report returned by the most recent {@link #loadAll()}. Never null. */
    public PluginLoadReport lastReport() {
        return lastReport == null ? PluginLoadReport.emptyReport() : lastReport;
    }

    @Override
    public void close() {
        releaseAll();
    }

    /**
     * Override the JVM stub: the Cordis Entry calls
     * {@code parent.tree.importByName(name)} which dispatches to
     * {@link #doImport(String)} (the extension point in the vendored
     * {@code EntryTree}). Returning the loaded {@link Class} makes the
     * standard Cordis instantiation path work; the entry class either
     * implements {@link com.openjiuwen.swarm.plugin.cordis.core.Plugin} or is a
     * {@code (Context, Object)} constructor.
     */
    @Override
    protected Object doImport(String name) {
        LoadedPlugin lp = loaded.get(name);
        return lp == null ? null : lp.entryClass;
    }

    /** Reverse of {@link #loadAll()}: release classloaders and clear loaded map. */
    public synchronized void releaseAll() {
        LOG.info("Cordis: Releasing {} loaded plugin(s)", loaded.size());
        for (LoadedPlugin lp : new ArrayList<>(loaded.values())) {
            try {
                lp.close();
            } catch (Exception e) {
                LOG.warn("Cordis: Error closing plugin classloader for {}: {}", lp.manifest.id(), e.getMessage());
            }
        }
        loaded.clear();
        loadedById.clear();
    }

    /**
     * Release a single plugin by its filename-derived name. Idempotent:
     * a second call is a no-op. Prefer {@link #releaseById(String)} for
     * manifest-id keyed release.
     */
    public synchronized void release(String name) {
        LoadedPlugin lp = loaded.remove(name);
        if (lp != null) {
            loadedById.remove(lp.manifest.id());
            LOG.info("Cordis: Releasing plugin {}", name);
            try {
                lp.close();
            } catch (Exception e) {
                LOG.warn("Cordis: Error closing plugin classloader for {}: {}", name, e.getMessage());
            }
        } else {
            LOG.debug("Cordis: Release requested for unknown or already released plugin {}", name);
        }
    }

    /**
     * Release a single plugin by its manifest id. Idempotent: a second
     * call is a no-op. Returns the released plugin, or null when the id
     * is unknown.
     */
    public synchronized LoadedPlugin releaseById(String manifestId) {
        Objects.requireNonNull(manifestId, "manifestId");
        LoadedPlugin lp = loadedById.remove(manifestId);
        if (lp == null) {
            LOG.debug("Cordis: Release requested for unknown or already released plugin id {}", manifestId);
            return null;
        }
        loaded.values().removeIf(v -> v == lp);
        LOG.info("Cordis: Releasing plugin id {} ({})", manifestId, lp.manifest().id());
        try {
            lp.close();
        } catch (Exception e) {
            LOG.warn("Cordis: Error closing plugin classloader for {}: {}", manifestId, e.getMessage());
        }
        return lp;
    }

    /** Look up a loaded plugin by manifest id. Returns null when unknown. */
    public synchronized LoadedPlugin findById(String manifestId) {
        return manifestId == null ? null : loadedById.get(manifestId);
    }

    /** Read-only view of currently loaded plugins (for tests and diagnostics). */
    public java.util.Collection<LoadedPlugin> loadedPlugins() {
        return java.util.Collections.unmodifiableCollection(loaded.values());
    }

    private LoadedPlugin loadOne(Path jar) throws IOException {
        PluginLoadReport.Origin origin = isBundledJar(jar)
                ? PluginLoadReport.Origin.BUNDLED
                : PluginLoadReport.Origin.USER;
        LOG.debug("Cordis: Opening plugin JAR {} (origin={})", jar, origin);
        try (JarFile jarFile = new JarFile(jar.toFile())) {
            PluginJarValidator.validate(jarFile, jar.getFileName().toString());
            PluginManifest manifest = readManifest(jarFile);
            LOG.debug("Cordis: Plugin manifest of {} ok (id={}, version={}, entry={}, provides={})",
                    jar, manifest.id(), manifest.version(), manifest.entry(), manifest.provides());
            URL[] urls = new URL[]{jar.toUri().toURL()};
            PluginClassLoader loader = new PluginClassLoader(manifest.id(), urls,
                    Thread.currentThread().getContextClassLoader() == null
                            ? JarPluginLoader.class.getClassLoader()
                            : Thread.currentThread().getContextClassLoader());
            Class<?> entryClass = loader.loadClass(manifest.entry());
            LOG.debug("Cordis: Entry class {} loaded for plugin {}", entryClass.getName(), manifest.id());
            return new LoadedPlugin(manifest, loader, entryClass, origin, jar);
        } catch (MalformedURLException e) {
            throw new IOException("Invalid plugin JAR URL: " + jar, e);
        } catch (ClassNotFoundException e) {
            throw new IOException("Entry class not found in plugin JAR: "
                    + e.getMessage(), e);
        }
    }

    private static void closeQuietly(LoadedPlugin lp) {
        try {
            lp.close();
        } catch (Exception e) {
            LOG.debug("Cordis: Error closing rejected plugin classloader for {}: {}",
                    lp.manifest.id(), e.getMessage());
        }
    }

    private static PluginManifest readManifest(JarFile jar) throws IOException {
        JarEntry entry = jar.getJarEntry(PluginManifestLoader.MANIFEST_FILENAME);
        if (entry == null) {
            LOG.warn("Cordis: Plugin manifest '{}' not found in {}", PluginManifestLoader.MANIFEST_FILENAME, jar.getName());
            throw new PluginManifestException(
                    "plugin manifest '" + PluginManifestLoader.MANIFEST_FILENAME + "' not found");
        }
        try (InputStream in = jar.getInputStream(entry)) {
            return PluginManifestLoader.load(in);
        }
    }

    private static List<Path> listPluginJars(Path dir) {
        List<Path> jars = new ArrayList<>();
        java.util.List<Path> listing;
        try (java.util.stream.Stream<Path> stream = Files.list(dir)) {
            listing = stream.toList();
        } catch (IOException e) {
            LOG.warn("Cordis: Could not list plugin directory {}: {}", dir, e.getMessage());
            return jars;
        }
        for (Path p : listing) {
            if (!p.getFileName().toString().endsWith(".jar")) continue;
            if (!Files.isSymbolicLink(p) && Files.isRegularFile(p)) {
                jars.add(p);
            } else {
                LOG.debug("Cordis: Skipping non-regular or symlinked plugin candidate {}", p);
            }
        }
        jars.sort(java.util.Comparator.comparing(p -> p.getFileName().toString()));
        return jars;
    }

    private static String deriveName(Path jar) {
        String file = jar.getFileName().toString();
        int dot = file.lastIndexOf('.');
        return dot < 0 ? file : file.substring(0, dot);
    }

    private static boolean isBundledJar(Path jar) {
        // Bundled plugin JARs live under a 'bundled' subdirectory inside
        // pluginsDir (extracted from jiuwenswarm-resources by PluginHost).
        // User-supplied JARs live directly in pluginsDir.
        Path bundledRoot = jar.getParent();
        return bundledRoot != null && "bundled".equals(bundledRoot.getFileName().toString());
    }

    /**
     * A successfully loaded plugin: manifest + classloader + entry class.
     * The classloader is closed in {@link #close()} — only call from
     * {@link #releaseAll()} / {@link #release(String)}.
     */
    public static final class LoadedPlugin implements AutoCloseable {
        private final PluginManifest manifest;
        private final PluginClassLoader classLoader;
        private final Class<?> entryClass;
        private final PluginLoadReport.Origin origin;
        private final Path jarPath;

        LoadedPlugin(PluginManifest manifest, PluginClassLoader classLoader,
                     Class<?> entryClass, PluginLoadReport.Origin origin, Path jarPath) {
            this.manifest = Objects.requireNonNull(manifest);
            this.classLoader = Objects.requireNonNull(classLoader);
            this.entryClass = Objects.requireNonNull(entryClass);
            this.origin = Objects.requireNonNull(origin);
            this.jarPath = Objects.requireNonNull(jarPath);
        }

        public PluginManifest manifest() {
            return manifest;
        }

        public PluginClassLoader classLoader() {
            return classLoader;
        }

        public Class<?> entryClass() {
            return entryClass;
        }

        public PluginLoadReport.Origin origin() {
            return origin;
        }

        /** Absolute normalized path of the JAR this plugin was loaded from. */
        public Path jarPath() {
            return jarPath;
        }

        @Override
        public void close() {
            try {
                classLoader.close();
            } catch (IOException e) {
                // swallowing IOException from URLClassLoader.close() is
                // documented harmless behaviour; log it for diagnostics.
                JarPluginLoader.LOG.info("Cordis: classloader close warning for {}: {}",
                        manifest.id(), e.getMessage());
            }
        }
    }

    /** Public-visible stable enum kept in the loader so callers can introspect status. */
    public static PluginLoadReport emptyReport() {
        return PluginLoadReport.emptyReport();
    }

    // Suppress unused-warning for the Enumeration import (kept to satisfy
    // some IDEs that flag unused imports inside nested static utility code).
    @SuppressWarnings("unused")
    private static <T> Enumeration<T> emptyEnum() {
        return java.util.Collections.emptyEnumeration();
    }
}
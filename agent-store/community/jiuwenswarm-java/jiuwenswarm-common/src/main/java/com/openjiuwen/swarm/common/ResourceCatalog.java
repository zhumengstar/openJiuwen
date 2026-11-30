/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * Catalog of the versioned resources shipped by {@code jiuwenswarm-resources}.
 *
 * <p>The catalog enumerates the packaged resource tree directly from the
 * classpath: an exploded Maven classes directory is walked on disk, and a JAR
 * (including a Spring Boot nested library JAR) is walked through its
 * {@link JarURLConnection}. This works without a generated index file in both
 * development classpath and packaged-JAR modes.
 */
public final class ResourceCatalog {
    /**
     * Anchor resource used to locate the JiuwenSwarm resources root on the
     * classpath. It must be a stable root-level file of the resources package.
     */
    static final String ANCHOR_RESOURCE = "config.yaml";

    private final ClassLoader classLoader;
    private final Map<String, Entry> entries;

    /** Create a catalog using the JiuwenSwarm application class loader. */
    public ResourceCatalog() {
        this(ResourceCatalog.class.getClassLoader());
    }

    /** Create a catalog from a specific class loader, primarily for embedding and tests. */
    public ResourceCatalog(ClassLoader classLoader) {
        this.classLoader = Objects.requireNonNull(classLoader, "classLoader");
        this.entries = loadEntries(classLoader);
    }

    private ResourceCatalog(ClassLoader classLoader, Map<String, Entry> entries) {
        this.classLoader = classLoader;
        this.entries = entries;
    }

    /** Create a map-backed catalog, primarily for tests and embedding. */
    public static ResourceCatalog forMap(Map<String, byte[]> contentByPath) {
        Objects.requireNonNull(contentByPath, "contentByPath");
        Map<String, Entry> loaded = new LinkedHashMap<>();
        contentByPath.keySet().stream().map(ResourceCatalog::normalize).sorted()
                .forEach(path -> loaded.put(path, new Entry(path)));
        ClassLoader loader = new ClassLoader(null) {
            @Override
            public InputStream getResourceAsStream(String name) {
                byte[] content = contentByPath.get(name);
                return content == null ? null : new ByteArrayInputStream(content);
            }
        };
        return new ResourceCatalog(loader, Collections.unmodifiableMap(loaded));
    }

    /** Return all entries in deterministic path order. */
    public List<Entry> entries() {
        return List.copyOf(entries.values());
    }

    /** Return entries beneath a resource directory, including an exact file match. */
    public List<Entry> entriesUnder(String prefix) {
        String normalized = normalize(prefix);
        String directoryPrefix = normalized.endsWith("/") ? normalized : normalized + "/";
        return entries.values().stream()
                .filter(entry -> entry.path().equals(normalized) || entry.path().startsWith(directoryPrefix))
                .toList();
    }

    /** Determine whether a packaged resource exists. */
    public boolean contains(String resourcePath) {
        return entries.containsKey(normalize(resourcePath));
    }

    /** Return metadata for a packaged resource. */
    public Entry entry(String resourcePath) {
        String normalized = normalize(resourcePath);
        Entry entry = entries.get(normalized);
        if (entry == null) {
            throw new IllegalArgumentException("Resource is not part of the packaged resources: " + normalized);
        }
        return entry;
    }

    /** Open a packaged resource from the classpath. The caller owns the returned stream. */
    public InputStream open(String resourcePath) throws IOException {
        Entry entry = entry(resourcePath);
        InputStream input = classLoader.getResourceAsStream(entry.path());
        if (input == null) {
            throw new IOException("Packaged resource is missing from the classpath: " + entry.path());
        }
        return input;
    }

    /** Validate and normalize a classpath-relative resource path. */
    public static String normalize(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("Resource path must not be blank");
        }
        String candidate = path.replace('\\', '/');
        if (candidate.startsWith("/") || candidate.endsWith("/") || candidate.contains("//")) {
            throw new IllegalArgumentException("Resource path must be a normalized relative path: " + path);
        }
        for (String segment : candidate.split("/")) {
            if (segment.isBlank() || ".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException("Unsafe resource path: " + path);
            }
        }
        return candidate;
    }

    private static Map<String, Entry> loadEntries(ClassLoader classLoader) {
        URL anchor = classLoader.getResource(ANCHOR_RESOURCE);
        if (anchor == null) {
            throw new IllegalStateException("The jiuwenswarm-resources artifact is missing from the runtime"
                    + " classpath (expected " + ANCHOR_RESOURCE + " at its root). Add the jiuwenswarm-resources"
                    + " module or JAR to the launcher classpath; gateway/server declare it transitively through"
                    + " jiuwenswarm-common, so an IDE run configuration or script classpath that omits it breaks"
                    + " workspace bootstrap.");
        }
        try {
            URLConnection connection = anchor.openConnection();
            connection.setUseCaches(false);
            if (connection instanceof JarURLConnection jarConnection) {
                return loadEntriesFromJar(jarConnection);
            }
            if ("file".equals(anchor.getProtocol())) {
                return loadEntriesFromDirectory(Path.of(anchor.toURI()).getParent());
            }
            throw new IllegalStateException("Unsupported packaged resource location: " + anchor);
        } catch (IOException | URISyntaxException e) {
            throw new IllegalStateException("Failed to enumerate JiuwenSwarm resources", e);
        }
    }

    private static Map<String, Entry> loadEntriesFromJar(JarURLConnection jarConnection) throws IOException {
        Map<String, Entry> loaded = new LinkedHashMap<>();
        try (JarFile jarFile = jarConnection.getJarFile()) {
            try (Stream<JarEntry> entries = jarFile.stream()) {
                entries.filter(entry -> !entry.isDirectory())
                        .map(JarEntry::getName)
                        .filter(ResourceCatalog::isCataloguedPath)
                        .sorted()
                        .forEach(path -> loaded.put(path, new Entry(path)));
            }
        }
        if (loaded.isEmpty()) {
            throw new IllegalStateException("JiuwenSwarm resource JAR is empty");
        }
        return loaded;
    }

    private static Map<String, Entry> loadEntriesFromDirectory(Path root) throws IOException {
        Map<String, Entry> loaded = new LinkedHashMap<>();
        try (Stream<Path> files = Files.walk(root)) {
            files.filter(Files::isRegularFile)
                    .map(file -> root.relativize(file).toString().replace('\\', '/'))
                    .filter(ResourceCatalog::isCataloguedPath)
                    .sorted()
                    .forEach(path -> loaded.put(path, new Entry(path)));
        }
        if (loaded.isEmpty()) {
            throw new IllegalStateException("JiuwenSwarm resources directory is empty: " + root);
        }
        return loaded;
    }

    /** Skip JAR build metadata so packaged and development enumerations stay identical. */
    private static boolean isCataloguedPath(String path) {
        if (!path.startsWith("META-INF/")) {
            return true;
        }
        return path.startsWith("META-INF/jiuwenswarm/");
    }

    /** Immutable identity of one packaged resource. */
    public record Entry(String path) {
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;

/** Discovers and opens Java JAR extensions without executing package managers. */
public final class ExtensionLoader implements AutoCloseable {
    public static final String MANIFEST_FILENAME = "extension.yaml";

    private static final List<String> PARENT_FIRST_PACKAGES = List.of(
            "java.", "javax.", "jakarta.", "org.slf4j.",
            "com.openjiuwen.swarm.common.extensions.");

    private final ClassLoader parent;
    private final String currentVersion;
    private final List<ExtensionSource> opened = new ArrayList<>();

    public ExtensionLoader(ClassLoader parent, String currentVersion) {
        this.parent = parent == null ? ExtensionLoader.class.getClassLoader() : parent;
        this.currentVersion = currentVersion == null || currentVersion.isBlank() ? "0" : currentVersion;
    }

    /** Return direct child directories containing an extension manifest. */
    public List<Path> discoverExtensionRoots(Collection<Path> searchPaths) throws IOException {
        Set<Path> roots = new LinkedHashSet<>();
        for (Path configured : searchPaths == null ? List.<Path>of() : searchPaths) {
            if (configured == null || !Files.exists(configured)) {
                continue;
            }
            Path base = configured.toAbsolutePath().normalize().toRealPath();
            if (!Files.isDirectory(base)) {
                continue;
            }
            try (var children = Files.list(base)) {
                for (Path child : children.sorted(Comparator.comparing(path -> path.getFileName().toString())).toList()) {
                    if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                        continue;
                    }
                    Path realChild = child.toRealPath();
                    if (!realChild.startsWith(base)) {
                        throw new SecurityException("extension directory escapes configured root: " + child.getFileName());
                    }
                    if (Files.isRegularFile(realChild.resolve(MANIFEST_FILENAME), LinkOption.NOFOLLOW_LINKS)) {
                        roots.add(realChild);
                    }
                }
            }
        }
        return List.copyOf(roots);
    }

    /** Validate a root, create its isolated class loader and discover providers. */
    public ExtensionSource open(Path extensionRoot) throws IOException {
        Path root = extensionRoot.toAbsolutePath().normalize().toRealPath();
        ExtensionMetadata manifest = readManifest(root.resolve(MANIFEST_FILENAME));
        manifest.validate();
        if (!value(manifest.getMinJiuwenswarmVersion()).isEmpty()
                && !isVersionSatisfied(currentVersion, ">=" + value(manifest.getMinJiuwenswarmVersion()))) {
            throw new IllegalArgumentException("requires JiuwenSwarm >= " + manifest.getMinJiuwenswarmVersion());
        }

        Path lib = root.resolve("lib");
        if (!Files.isDirectory(lib, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("extension lib directory is missing");
        }
        List<Path> jars = new ArrayList<>();
        try (var files = Files.list(lib)) {
            for (Path candidate : files.filter(path -> path.getFileName().toString().endsWith(".jar"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString())).toList()) {
                if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
                    throw new SecurityException("extension JAR must be a regular file: " + candidate.getFileName());
                }
                Path realJar = candidate.toRealPath();
                if (!realJar.startsWith(root)) {
                    throw new SecurityException("extension JAR escapes extension root: " + candidate.getFileName());
                }
                jars.add(realJar);
            }
        }
        if (jars.isEmpty()) {
            throw new IllegalArgumentException("extension lib directory contains no JAR files");
        }

        URL[] urls = new URL[jars.size()];
        for (int i = 0; i < jars.size(); i++) {
            urls[i] = jars.get(i).toUri().toURL();
        }
        PluginClassLoader loader = new PluginClassLoader(urls, parent);
        try {
            List<ExtensionProvider> providers = new ArrayList<>();
            ServiceLoader.load(ExtensionProvider.class, loader).forEach(providers::add);
            if (providers.isEmpty()) {
                throw new IllegalArgumentException("no ExtensionProvider service is declared");
            }
            ExtensionSource source = new ExtensionSource(root, jars, manifest, loader, providers);
            opened.add(source);
            return source;
        } catch (RuntimeException | ServiceConfigurationError error) {
            loader.close();
            throw error;
        }
    }

    /** Deterministic dependency order for external sources. */
    public List<ExtensionSource> dependencyOrder(Collection<ExtensionSource> sources, Set<String> alreadyAvailable) {
        Map<String, ExtensionSource> byId = new LinkedHashMap<>();
        for (ExtensionSource source : sources) {
            String id = source.manifest().getId();
            if (byId.putIfAbsent(id, source) != null || alreadyAvailable.contains(id)) {
                throw new IllegalArgumentException("duplicate extension id: " + id);
            }
        }
        List<ExtensionSource> ordered = new ArrayList<>();
        Map<String, Visit> visits = new LinkedHashMap<>();
        for (String id : byId.keySet().stream().sorted().toList()) {
            visit(id, byId, alreadyAvailable, visits, new ArrayDeque<>(), ordered);
        }
        return ordered;
    }

    public static boolean isVersionSatisfied(String actual, String constraint) {
        String required = value(constraint);
        if (required.isEmpty()) {
            return true;
        }
        if (required.startsWith(">=")) {
            return compareVersions(actual, required.substring(2)) >= 0;
        }
        if (required.startsWith(">") || required.startsWith("<") || required.startsWith("~")
                || required.startsWith("^")) {
            throw new IllegalArgumentException("unsupported extension version constraint: " + required);
        }
        return compareVersions(actual, required) == 0;
    }

    /** Validate the JSON-Schema subset used by extension configuration manifests. */
    public static void validateConfig(ExtensionMetadata metadata, Object config) {
        Map<String, Object> schema = metadata.getConfigSchema();
        if (schema == null || schema.isEmpty()) return;
        validateSchemaValue(schema, config == null ? Map.of() : config, "config");
    }

    @SuppressWarnings("unchecked")
    private static void validateSchemaValue(Map<String, Object> schema, Object value, String path) {
        String type = ExtensionLoader.value(schema.get("type"));
        if (!type.isEmpty() && !matchesType(type, value)) {
            throw new IllegalArgumentException(path + " must be " + type);
        }
        Object enums = schema.get("enum");
        if (enums instanceof Collection<?> allowed && !allowed.contains(value)) {
            throw new IllegalArgumentException(path + " is not an allowed value");
        }
        if (!(value instanceof Map<?, ?> rawObject)) return;
        Map<String, Object> object = new LinkedHashMap<>();
        rawObject.forEach((key, item) -> object.put(String.valueOf(key), item));
        if (schema.get("required") instanceof Collection<?> required) {
            for (Object key : required) {
                if (key != null && !object.containsKey(String.valueOf(key))) {
                    throw new IllegalArgumentException(path + "." + key + " is required");
                }
            }
        }
        Map<String, Object> properties = new LinkedHashMap<>();
        if (schema.get("properties") instanceof Map<?, ?> rawProperties) {
            rawProperties.forEach((key, item) -> properties.put(String.valueOf(key), item));
        }
        if (Boolean.FALSE.equals(schema.get("additionalProperties"))) {
            for (String key : object.keySet()) {
                if (!properties.containsKey(key)) throw new IllegalArgumentException(path + "." + key + " is unknown");
            }
        }
        for (var property : properties.entrySet()) {
            if (object.containsKey(property.getKey()) && property.getValue() instanceof Map<?, ?> rawSchema) {
                Map<String, Object> child = new LinkedHashMap<>();
                rawSchema.forEach((key, item) -> child.put(String.valueOf(key), item));
                validateSchemaValue(child, object.get(property.getKey()), path + "." + property.getKey());
            }
        }
    }

    private static boolean matchesType(String type, Object value) {
        return switch (type) {
            case "object" -> value instanceof Map<?, ?>;
            case "array" -> value instanceof Collection<?>;
            case "string" -> value instanceof String;
            case "integer" -> value instanceof Byte || value instanceof Short || value instanceof Integer
                    || value instanceof Long || value instanceof java.math.BigInteger;
            case "number" -> value instanceof Number;
            case "boolean" -> value instanceof Boolean;
            case "null" -> value == null;
            default -> throw new IllegalArgumentException("unsupported config schema type: " + type);
        };
    }

    static int compareVersions(String left, String right) {
        String[] a = value(left).replace("-SNAPSHOT", "").split("[._+-]");
        String[] b = value(right).replace("-SNAPSHOT", "").split("[._+-]");
        int length = Math.max(a.length, b.length);
        for (int i = 0; i < length; i++) {
            String av = i < a.length ? a[i] : "0";
            String bv = i < b.length ? b[i] : "0";
            int compared = compareToken(av, bv);
            if (compared != 0) {
                return compared;
            }
        }
        return 0;
    }

    private static int compareToken(String left, String right) {
        if (left.chars().allMatch(Character::isDigit) && right.chars().allMatch(Character::isDigit)) {
            return new java.math.BigInteger(left).compareTo(new java.math.BigInteger(right));
        }
        return left.compareToIgnoreCase(right);
    }

    private static void visit(String id, Map<String, ExtensionSource> sources, Set<String> available,
            Map<String, Visit> visits, Deque<String> path, List<ExtensionSource> ordered) {
        Visit state = visits.get(id);
        if (state == Visit.DONE) {
            return;
        }
        if (state == Visit.ACTIVE) {
            path.addLast(id);
            throw new IllegalArgumentException("extension dependency cycle: " + String.join(" -> ", path));
        }
        ExtensionSource source = sources.get(id);
        if (source == null) {
            if (!available.contains(id)) {
                throw new IllegalArgumentException("missing extension dependency: " + id);
            }
            return;
        }
        visits.put(id, Visit.ACTIVE);
        path.addLast(id);
        for (Map.Entry<String, String> dependency : source.manifest().getDependencies().entrySet().stream()
                .sorted(Map.Entry.comparingByKey()).toList()) {
            ExtensionSource target = sources.get(dependency.getKey());
            if (target == null && !available.contains(dependency.getKey())) {
                throw new IllegalArgumentException("missing extension dependency: " + dependency.getKey());
            }
            if (target != null && !isVersionSatisfied(target.manifest().getVersion(), dependency.getValue())) {
                throw new IllegalArgumentException("extension dependency version mismatch: " + dependency.getKey());
            }
            visit(dependency.getKey(), sources, available, visits, path, ordered);
        }
        path.removeLast();
        visits.put(id, Visit.DONE);
        ordered.add(source);
    }

    @SuppressWarnings("unchecked")
    private static ExtensionMetadata readManifest(Path manifestPath) throws IOException {
        if (!Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("extension manifest is missing");
        }
        Object loaded;
        try (var input = Files.newInputStream(manifestPath)) {
            loaded = new Yaml().load(input);
        }
        if (!(loaded instanceof Map<?, ?> raw)) {
            throw new IllegalArgumentException("extension manifest must be a YAML object");
        }
        Map<String, Object> values = new LinkedHashMap<>();
        raw.forEach((key, item) -> values.put(String.valueOf(key), item));
        Map<String, String> dependencies = new LinkedHashMap<>();
        Object rawDependencies = values.get("dependencies");
        if (rawDependencies instanceof Map<?, ?> dependencyMap) {
            dependencyMap.forEach((key, item) -> dependencies.put(String.valueOf(key), value(item)));
        } else if (rawDependencies != null) {
            throw new IllegalArgumentException("extension dependencies must be a YAML object");
        }
        Map<String, Object> schema = null;
        Object rawSchema = values.get("config_schema");
        if (rawSchema instanceof Map<?, ?> schemaMap) {
            Map<String, Object> parsedSchema = new LinkedHashMap<>();
            schemaMap.forEach((key, item) -> parsedSchema.put(String.valueOf(key), item));
            schema = parsedSchema;
        } else if (rawSchema != null) {
            throw new IllegalArgumentException("extension config_schema must be a YAML object");
        }
        return new ExtensionMetadata(value(values.get("id")), value(values.get("name")),
                value(values.get("version")), value(values.get("description")), value(values.get("author")),
                value(values.get("min_jiuwenswarm_version")), dependencies, schema);
    }

    private static String value(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    @Override
    public void close() {
        for (int i = opened.size() - 1; i >= 0; i--) {
            try {
                opened.get(i).close();
            } catch (IOException ignored) {
                // Best-effort cleanup; callers already received the extension shutdown result.
            }
        }
        opened.clear();
    }

    private enum Visit { ACTIVE, DONE }

    private static final class PluginClassLoader extends URLClassLoader {
        private PluginClassLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> loadedClass = findLoadedClass(name);
                if (loadedClass == null) {
                    if (PARENT_FIRST_PACKAGES.stream().anyMatch(name::startsWith)) {
                        loadedClass = super.loadClass(name, false);
                    } else {
                        try {
                            loadedClass = findClass(name);
                        } catch (ClassNotFoundException ignored) {
                            loadedClass = super.loadClass(name, false);
                        }
                    }
                }
                if (resolve) {
                    resolveClass(loadedClass);
                }
                return loadedClass;
            }
        }
    }
}

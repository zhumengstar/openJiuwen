/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.yaml.snakeyaml.Yaml;

/** Fixed allow-list of packaged Python, Node, and shell skill entry points. */
public final class ExecutableCatalog {
    public static final String CATALOG_RESOURCE = "META-INF/jiuwenswarm/executables.yaml";

    private final Map<String, Descriptor> descriptors;

    public ExecutableCatalog() {
        this(ExecutableCatalog.class.getClassLoader());
    }

    /** Create a catalog from a specific class loader, primarily for embedding and tests. */
    public ExecutableCatalog(ClassLoader classLoader) {
        Objects.requireNonNull(classLoader, "classLoader");
        Map<String, Descriptor> loaded = new LinkedHashMap<>();
        try (InputStream input = classLoader.getResourceAsStream(CATALOG_RESOURCE)) {
            if (input == null) {
                // No declared catalog: the allow-list stays empty and every run request
                // fails with a stable "Unknown executable id" boundary error.
                this.descriptors = Map.copyOf(loaded);
                return;
            }
            Object document = new Yaml().load(input);
            if (!(document instanceof Map<?, ?> root) || !(root.get("executables") instanceof List<?> list)) {
                throw new IllegalStateException("Invalid executable catalog root");
            }
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> raw)) {
                    throw new IllegalStateException("Invalid executable catalog item");
                }
                String id = required(raw, "id");
                RuntimeKind runtime = RuntimeKind.valueOf(required(raw, "runtime").toUpperCase());
                String dependencyGroup = required(raw, "dependency_group");
                TimeoutKind timeout = TimeoutKind.valueOf(required(raw, "timeout").toUpperCase());
                String javaPriority = required(raw, "java_priority");
                if (!(raw.get("entries") instanceof List<?> rawEntries) || rawEntries.isEmpty()) {
                    throw new IllegalStateException("Executable has no entries: " + id);
                }
                List<String> entries = new ArrayList<>();
                for (Object rawEntry : rawEntries) {
                    entries.add(ResourceCatalog.normalize(String.valueOf(rawEntry)));
                }
                Descriptor descriptor = new Descriptor(id, runtime, dependencyGroup, timeout, javaPriority,
                        List.copyOf(entries));
                if (loaded.put(id, descriptor) != null) {
                    throw new IllegalStateException("Duplicate executable id: " + id);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load executable catalog", e);
        }
        this.descriptors = Map.copyOf(loaded);
    }

    public List<Descriptor> descriptors() {
        return descriptors.values().stream().sorted((left, right) -> left.id().compareTo(right.id())).toList();
    }

    public Descriptor descriptor(String id) {
        Descriptor descriptor = descriptors.get(id);
        if (descriptor == null) {
            throw new IllegalArgumentException("Unknown executable id: " + id);
        }
        return descriptor;
    }

    /** Resolve an exact allow-listed entry point for a skill. */
    public EntryPoint resolve(String id, String entryPath) {
        Descriptor descriptor = descriptor(id);
        String normalized = ResourceCatalog.normalize(entryPath);
        if (!descriptor.entries().contains(normalized)) {
            throw new IllegalArgumentException("Entry point is not allow-listed for " + id + ": " + normalized);
        }
        return new EntryPoint(descriptor, normalized);
    }

    private static String required(Map<?, ?> map, String key) {
        Object value = map.get(key);
        String text = value == null ? "" : String.valueOf(value).trim();
        if (text.isEmpty()) {
            throw new IllegalStateException("Missing executable catalog field: " + key);
        }
        return text;
    }

    public enum RuntimeKind {
        PYTHON,
        NODE,
        BASH
    }

    public enum TimeoutKind {
        SHORT,
        LONG
    }

    public record Descriptor(String id, RuntimeKind runtime, String dependencyGroup, TimeoutKind timeout,
            String javaPriority, List<String> entries) {
    }

    public record EntryPoint(Descriptor descriptor, String path) {
    }
}

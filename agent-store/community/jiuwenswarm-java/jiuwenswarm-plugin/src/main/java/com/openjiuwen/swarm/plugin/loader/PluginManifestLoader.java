/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.loader;

import com.openjiuwen.swarm.plugin.spi.PluginManifest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Parses and validates a {@code plugin.yaml} manifest from the bytes of a
 * plugin JAR entry. The schema is frozen for the 0.2.5 release.
 */
public final class PluginManifestLoader {

    private static final Logger LOG = LoggerFactory.getLogger(PluginManifestLoader.class);

    /** Manifest file name inside plugin JARs (per plan §4.3). */
    public static final String MANIFEST_FILENAME = "plugin.yaml";

    /** api-version values this loader knows how to validate. */
    public static final String SUPPORTED_API_VERSION = "1";

    private PluginManifestLoader() {
    }

    /**
     * Parse and validate a manifest from an input stream. The stream is
     * fully consumed; the caller is responsible for closing it.
     *
     * @throws PluginManifestException if any field is missing or invalid
     */
    public static PluginManifest load(InputStream in) {
        Objects.requireNonNull(in, "in");
        Object parsed = new Yaml().load(in);
        if (!(parsed instanceof Map<?, ?> root)) {
            throw new PluginManifestException("plugin manifest root must be a YAML mapping");
        }
        String id = stringField(root, "id");
        String name = stringField(root, "name");
        // version is optional; absent falls back to "0.0.0" (matches PluginManifest semantics)
        String version = root.get("version") instanceof String v && !v.isBlank()
                ? v.trim() : "0.0.0";
        String apiVersion = stringField(root, "api-version");
        String entry = stringField(root, "entry");
        List<String> provides = stringListField(root, "provides");
        if (!SUPPORTED_API_VERSION.equals(apiVersion)) {
            throw new PluginManifestException(
                    "unsupported api-version: " + apiVersion + " (loader supports "
                            + SUPPORTED_API_VERSION + ")");
        }
        if (provides.isEmpty()) {
            throw new PluginManifestException("plugin manifest 'provides' must list at least one slot");
        }
        PluginManifest manifest = new PluginManifest(id, name == null ? id : name,
                version == null ? "0.0.0" : version, apiVersion, entry, provides);
        LOG.debug("Cordis: Parsed plugin manifest (id={}, version={}, api-version={}, entry={}, provides={})",
                manifest.id(), manifest.version(), manifest.apiVersion(), manifest.entry(), manifest.provides());
        return manifest;
    }

    /**
     * Parse a manifest from UTF-8 bytes (convenience for tests / small files).
     */
    public static PluginManifest load(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        java.io.ByteArrayInputStream bin = new java.io.ByteArrayInputStream(bytes);
        try {
            return load(bin);
        } finally {
            try {
                bin.close();
            } catch (java.io.IOException ignored) {
                // nothing useful to do
            }
        }
    }

    /**
     * Parse a manifest from a UTF-8 string.
     */
    public static PluginManifest load(String yaml) {
        return load(yaml.getBytes(StandardCharsets.UTF_8));
    }

    private static String stringField(Map<?, ?> root, String name) {
        Object v = root.get(name);
        if (v == null) {
            throw new PluginManifestException("plugin manifest missing required field: " + name);
        }
        if (!(v instanceof String s)) {
            throw new PluginManifestException(
                    "plugin manifest field '" + name + "' must be a string, got " + v.getClass().getName());
        }
        String trimmed = s.trim();
        if (trimmed.isEmpty()) {
            throw new PluginManifestException("plugin manifest field '" + name + "' must not be blank");
        }
        return trimmed;
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringListField(Map<?, ?> root, String name) {
        Object v = root.get(name);
        if (v == null) {
            return List.of();
        }
        if (!(v instanceof List<?> raw)) {
            throw new PluginManifestException(
                    "plugin manifest field '" + name + "' must be a list, got " + v.getClass().getName());
        }
        List<String> out = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (!(item instanceof String s) || s.isBlank()) {
                throw new PluginManifestException(
                        "plugin manifest '" + name + "' entries must be non-blank strings");
            }
            out.add(s.trim());
        }
        return out;
    }
}
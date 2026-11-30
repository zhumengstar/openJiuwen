/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions;

import com.openjiuwen.swarm.common.extensions.BaseExtension;
import com.openjiuwen.swarm.common.extensions.ExtensionMetadata;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** Base class that loads Python-compatible {@code extension.yaml} metadata. */
public abstract class ManifestExtension implements BaseExtension {
    private Path extensionDirectory;
    private ExtensionMetadata metadata;

    protected ManifestExtension() {
    }

    protected ManifestExtension(Path extensionDirectory) {
        setExtensionDirectory(extensionDirectory);
    }

    public final void setExtensionDirectory(Path value) {
        extensionDirectory = value == null ? null : value.toAbsolutePath().normalize();
        metadata = null;
    }

    protected final Path getExtensionDirectory() {
        return extensionDirectory;
    }

    @Override
    public final synchronized ExtensionMetadata getMetadata() {
        if (metadata == null) {
            metadata = loadMetadata();
            metadata.validate();
        }
        return metadata;
    }

    protected ExtensionMetadata loadMetadata() {
        if (extensionDirectory == null) {
            throw new IllegalStateException("extension directory has not been set");
        }
        Path manifest = extensionDirectory.resolve("extension.yaml").normalize();
        if (!manifest.getParent().equals(extensionDirectory) || !Files.isRegularFile(manifest)) {
            throw new IllegalStateException("extension manifest not found: " + manifest);
        }
        try (InputStream input = Files.newInputStream(manifest)) {
            Object loaded = new Yaml().load(input);
            if (!(loaded instanceof Map<?, ?> raw)) {
                throw new IllegalArgumentException("extension manifest must be a mapping: " + manifest);
            }
            return toMetadata(raw);
        } catch (IOException error) {
            throw new IllegalStateException("failed to read extension manifest: " + manifest, error);
        }
    }

    protected final Map<String, Object> loadExtensionConfig() {
        if (extensionDirectory == null) {
            return Map.of();
        }
        Path config = extensionDirectory.resolve("config.yaml").normalize();
        if (!config.getParent().equals(extensionDirectory) || !Files.isRegularFile(config)) {
            return Map.of();
        }
        try (InputStream input = Files.newInputStream(config)) {
            Object loaded = new Yaml().load(input);
            if (!(loaded instanceof Map<?, ?> raw)) {
                return Map.of();
            }
            return stringObjectMap(raw);
        } catch (IOException error) {
            throw new IllegalStateException("failed to read extension config: " + config, error);
        }
    }

    private static ExtensionMetadata toMetadata(Map<?, ?> raw) {
        Map<String, String> dependencies = new LinkedHashMap<>();
        if (raw.get("dependencies") instanceof Map<?, ?> deps) {
            deps.forEach((key, value) -> dependencies.put(String.valueOf(key), value == null ? "" : String.valueOf(value)));
        }
        Map<String, Object> schema = raw.get("config_schema") instanceof Map<?, ?> map ? stringObjectMap(map) : null;
        return new ExtensionMetadata(text(raw, "id"), text(raw, "name"), text(raw, "version"),
                text(raw, "description"), text(raw, "author"), text(raw, "min_jiuwenswarm_version"),
                dependencies, schema);
    }

    private static String text(Map<?, ?> source, String key) {
        Object value = source.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    private static Map<String, Object> stringObjectMap(Map<?, ?> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }
}

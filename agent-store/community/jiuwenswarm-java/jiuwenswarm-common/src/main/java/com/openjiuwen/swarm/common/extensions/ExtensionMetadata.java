/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Metadata declared by an extension manifest. */
public class ExtensionMetadata {
    private String id;
    private String name;
    private String version;
    private String description;
    private String author;
    private String minJiuwenswarmVersion;
    private Map<String, String> dependencies = new LinkedHashMap<>();
    private Map<String, Object> configSchema;

    public ExtensionMetadata() {
    }

    /** Backward-compatible constructor retained for existing callers. */
    public ExtensionMetadata(String name, String version, String description) {
        this(name, name, version, description, "", "", Map.of(), null);
    }

    public ExtensionMetadata(String id, String name, String version, String description, String author,
            String minJiuwenswarmVersion, Map<String, String> dependencies, Map<String, Object> configSchema) {
        this.id = id;
        this.name = name;
        this.version = version;
        this.description = description;
        this.author = author;
        this.minJiuwenswarmVersion = minJiuwenswarmVersion;
        setDependencies(dependencies);
        this.configSchema = configSchema == null ? null : new LinkedHashMap<>(configSchema);
    }

    public void validate() {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("extension metadata id cannot be blank");
        }
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("extension metadata name cannot be blank");
        }
        if (version == null || version.isBlank()) {
            throw new IllegalArgumentException("extension metadata version cannot be blank");
        }
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getVersion() { return version; }
    public void setVersion(String version) { this.version = version; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getAuthor() { return author; }
    public void setAuthor(String author) { this.author = author; }
    public String getMinJiuwenswarmVersion() { return minJiuwenswarmVersion; }
    public void setMinJiuwenswarmVersion(String value) { this.minJiuwenswarmVersion = value; }
    public Map<String, String> getDependencies() { return Map.copyOf(dependencies); }
    public void setDependencies(Map<String, String> value) {
        dependencies = value == null ? new LinkedHashMap<>() : new LinkedHashMap<>(value);
    }
    public Map<String, Object> getConfigSchema() {
        return configSchema == null ? null : Map.copyOf(configSchema);
    }
    public void setConfigSchema(Map<String, Object> value) {
        configSchema = value == null ? null : new LinkedHashMap<>(value);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof ExtensionMetadata that)) return false;
        return Objects.equals(id, that.id) && Objects.equals(version, that.version);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, version);
    }
}

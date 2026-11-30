/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.spi;

import java.util.List;
import java.util.Objects;

/**
 * Parsed, validated form of a plugin JAR's {@code plugin.yaml} manifest.
 *
 * <p>The manifest declares a plugin's identity, the entry class to
 * instantiate, and the list of Cordis service slots the plugin
 * provides. {@link com.openjiuwen.swarm.plugin.loader.PluginManifestLoader}
 * constructs this from bytes; the host enforces its invariants before
 * accepting a plugin.
 *
 * <p>The schema is intentionally frozen for the first release (see
 * {@code docs/jiuwenswarm-model-cordis-plugin-plan.md} §4.3):
 *
 * <pre>{@code
 * id: model-jiuwen-openai
 * name: JiuwenSwarm OpenAI-Compatible Model Provider
 * version: 1.0.0
 * api-version: "1"
 * entry: com.openjiuwen.swarm.plugin.model.openai.JiuwenOpenAiModelPlugin
 * provides:
 *   - model/JiuwenSwarmOpenAI
 * }</pre>
 *
 * @since 0.2.5
 */
public record PluginManifest(
        String id,
        String name,
        String version,
        String apiVersion,
        String entry,
        List<String> provides) {

    public PluginManifest {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(entry, "entry");
        Objects.requireNonNull(apiVersion, "api-version");
        Objects.requireNonNull(provides, "provides");
        if (id.isBlank()) {
            throw new IllegalArgumentException("plugin manifest id must not be blank");
        }
        if (entry.isBlank()) {
            throw new IllegalArgumentException("plugin manifest entry must not be blank");
        }
        if (apiVersion.isBlank()) {
            throw new IllegalArgumentException("plugin manifest api-version must not be blank");
        }
        provides = List.copyOf(provides);
    }

    /** Returns the canonical id used to address the plugin in the loader. */
    public String canonicalId() {
        return id;
    }
}
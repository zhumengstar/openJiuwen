/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch.bundle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openjiuwen.studio.dsl.fetch.error.FetchException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Writes FEAT-031 §4 Path-A model mapping convention into the offline bundle: modelId →
 * endpoint/apiKey placeholders derived from IR {@code configs.model.modelName}. Secrets are left
 * blank / env-placeholder for the host to fill locally.
 *
 * @since 0.1.1
 */
public final class ModelMappingConventionWriter {
    /**
     * RELATIVE_PATH field.
     */
    public static final String RELATIVE_PATH = "model-mapping.json";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Creates a new ModelMappingConventionWriter instance.
     */
    private ModelMappingConventionWriter() {
        throw new AssertionError("no ModelMappingConventionWriter instances");
    }

    /**
     * write.
     *
     * @param bundleDir Path value
     * @param irPathToLocal {@code Map<String, String>} value
     * @return String result
     */
    public static String write(Path bundleDir, Map<String, String> irPathToLocal) {
        if (bundleDir == null) {
            throw new FetchException("FETCH_BUNDLE_INVALID", "bundleDir is null");
        }
        Set<String> modelNames = new TreeSet<>();
        if (irPathToLocal != null) {
            for (String relative : irPathToLocal.values()) {
                Path irFile = bundleDir.resolve(relative).normalize();
                if (!Files.isRegularFile(irFile)) {
                    continue;
                }
                try {
                    collectModelNames(MAPPER.readTree(Files.readAllBytes(irFile)), modelNames);
                } catch (IOException e) {
                    // skip unreadable IR; fetch already succeeded for that object
                }
            }
        }

        ObjectNode root = MAPPER.createObjectNode();
        root.put("schemaVersion", "1");
        root.put(
                "description",
                "FEAT-031 §4 modelId → endpoint/apiKey convention. "
                        + "Fill endpoint/apiKey per environment; do not commit real secrets. "
                        + "Runtime resolves configs.model.modelName against this map (or host overlay).");
        ObjectNode models = root.putObject("models");
        for (String name : modelNames) {
            ObjectNode entry = models.putObject(name);
            entry.put("endpoint", "");
            entry.put("apiKey", "");
        }

        Path out = bundleDir.resolve(RELATIVE_PATH);
        try {
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(out.toFile(), root);
        } catch (IOException e) {
            throw new FetchException(
                    "FETCH_BUNDLE_INVALID", "cannot write " + RELATIVE_PATH, e);
        }
        return RELATIVE_PATH;
    }

    /**
     * collect model names.
     *
     * @param root JsonNode value
     * @param out Set<String> value
     */
    static void collectModelNames(JsonNode root, Set<String> out) {
        if (root == null || out == null) {
            return;
        }
        JsonNode components = root.get("components");
        if (components == null || !components.isArray()) {
            return;
        }
        for (JsonNode comp : components) {
            JsonNode configs = comp.get("configs");
            if (configs == null || !configs.isObject()) {
                continue;
            }
            addModelName(configs.get("model"), out);
            addModelName(configs.get("modelConfig"), out);
            // Some IRs nest model under llm / llmConfig
            addModelName(configs.get("llm"), out);
            addModelName(configs.get("llmConfig"), out);
            JsonNode modelName = configs.get("modelName");
            if (modelName != null && modelName.isTextual() && !modelName.asText().isBlank()) {
                out.add(modelName.asText().trim());
            }
        }
    }

    /**
     * add model name.
     *
     * @param modelNode JsonNode value
     * @param out Set<String> value
     */
    private static void addModelName(JsonNode modelNode, Set<String> out) {
        if (modelNode == null) {
            return;
        }
        if (modelNode.isTextual() && !modelNode.asText().isBlank()) {
            out.add(modelNode.asText().trim());
            return;
        }
        if (!modelNode.isObject()) {
            return;
        }
        JsonNode name = modelNode.get("modelName");
        if (name == null) {
            name = modelNode.get("model_name");
        }
        if (name == null) {
            name = modelNode.get("name");
        }
        if (name != null && name.isTextual() && !name.asText().isBlank()) {
            out.add(name.asText().trim());
        }
    }
}

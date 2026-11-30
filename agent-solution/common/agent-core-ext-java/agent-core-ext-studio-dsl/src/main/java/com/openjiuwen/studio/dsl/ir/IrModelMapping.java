/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.session.AgentSessionApi;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * FEAT-031 §4 model endpoint/key mapping: {@code modelId → endpoint/apiKey}. Loaded from Path-A
 * {@code model-mapping.json} and/or host overlay. Execution-time contract: host writes
 * {@link #toLlmExtraConfigsState()} onto Agent global state via {@link #applyToAgentSession}
 * before invoke; LLM / Extractor / IntentDetection read
 * {@code getGlobalState("llm_extra_configs").model_map}.
 *
 * @since 0.1.1
 */
public final class IrModelMapping {
    /**
     * Agent/Workflow global-state key holding LLM extra configs.
     */
    public static final String SESSION_LLM_EXTRA_CONFIGS_KEY = "llm_extra_configs";

    /**
     * Nested key under {@link #SESSION_LLM_EXTRA_CONFIGS_KEY} for the model table.
     */
    public static final String SESSION_MODEL_MAP_KEY = "model_map";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Map<String, Entry> models;

    /**
     * Asset id → Studio gateway {@code model_name} (e.g. {@code openaiApi|glm4_…}).
     * Kept beside {@link Entry} so Entry stays ≤5 ctor params (codecheck G.MET.01).
     */
    private final Map<String, String> requestModels;

    /**
     * Creates a new IrModelMapping instance.
     *
     * @param models {@code Map<String, Entry>} value
     */
    public IrModelMapping(final Map<String, Entry> models) {
        this(models, Map.of());
    }

    /**
     * Creates a mapping with optional per-id request model names.
     *
     * @param models {@code Map<String, Entry>} value
     * @param requestModels asset id → outbound {@code model} string
     */
    public IrModelMapping(
            final Map<String, Entry> models, final Map<String, String> requestModels) {
        this.models =
                models == null || models.isEmpty()
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(models));
        this.requestModels =
                requestModels == null || requestModels.isEmpty()
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(requestModels));
    }

    /**
     * empty.
     *
     * @return IrModelMapping result
     */
    public static IrModelMapping empty() {
        return new IrModelMapping(Map.of(), Map.of());
    }

    /**
     * from json bytes.
     *
     * @param json byte[] value
     * @return IrModelMapping result
     */
    public static IrModelMapping fromJsonBytes(byte[] json) {
        try {
            return fromJsonNode(MAPPER.readTree(json));
        } catch (IOException e) {
            throw new IrAssembleException("IR_MODEL_MAPPING_INVALID", "cannot parse model mapping JSON", e);
        }
    }

    /**
     * from json file.
     *
     * @param file Path value
     * @return IrModelMapping result
     */
    public static IrModelMapping fromJsonFile(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            throw new IrAssembleException(
                    "IR_MODEL_MAPPING_MISSING", "model mapping file not found: " + file);
        }
        try {
            return fromJsonBytes(Files.readAllBytes(file));
        } catch (IOException e) {
            throw new IrAssembleException(
                    "IR_MODEL_MAPPING_INVALID", "cannot read model mapping file: " + file, e);
        }
    }

    /**
     * from json node.
     *
     * @param root JsonNode value
     * @return IrModelMapping result
     */
    @SuppressWarnings("unchecked")
    public static IrModelMapping fromJsonNode(JsonNode root) {
        if (root == null || root.isNull()) {
            return empty();
        }
        JsonNode modelsNode = root.get("models");
        if (modelsNode == null || !modelsNode.isObject()) {
            // Allow flat map: { "modelId": { "endpoint": "...", "apiKey": "..." } }
            if (root.isObject() && root.get("schemaVersion") == null) {
                modelsNode = root;
            } else {
                return empty();
            }
        }
        final Map<String, Entry> out = new LinkedHashMap<>();
        final Map<String, String> requestOut = new LinkedHashMap<>();
        modelsNode.fields().forEachRemaining(e -> {
            final String id = e.getKey();
            final JsonNode v = e.getValue();
            if (id == null || id.isBlank() || v == null || !v.isObject()) {
                return;
            }
            final String trimmed = id.trim();
            final String endpoint =
                    text(v, "endpoint", "api_base", "apiBase", "base_url", "baseUrl");
            final String apiKey = text(v, "apiKey", "api_key", "api-key");
            final String provider = text(v, "clientProvider", "client_provider", "provider");
            out.put(trimmed, new Entry(trimmed, endpoint, apiKey, provider, readHeaders(v)));
            final String requestModel =
                    text(
                            v,
                            "model_name",
                            "request_model",
                            "requestModel",
                            "upstream_model_name");
            if (!requestModel.isBlank()) {
                requestOut.put(trimmed, requestModel);
            }
        });
        return new IrModelMapping(out, requestOut);
    }

    /**
     * merge.
     *
     * @param other IrModelMapping value
     * @return IrModelMapping result
     */
    public IrModelMapping merge(final IrModelMapping other) {
        if (other == null || (other.models.isEmpty() && other.requestModels.isEmpty())) {
            return this;
        }
        if (models.isEmpty() && requestModels.isEmpty()) {
            return other;
        }
        final Map<String, Entry> merged = new LinkedHashMap<>(models);
        merged.putAll(other.models);
        final Map<String, String> mergedReq = new LinkedHashMap<>(requestModels);
        mergedReq.putAll(other.requestModels);
        return new IrModelMapping(merged, mergedReq);
    }

    public Map<String, Entry> models() {
        return models;
    }

    /**
     * get.
     *
     * @param modelId String value
     * @return Optional&lt;Entry&gt; result
     */
    public Optional<Entry> get(String modelId) {
        if (modelId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(models.get(modelId));
    }

    /**
     * Returns whether empty.
     *
     * @return boolean result
     */
    public boolean isEmpty() {
        return models.isEmpty();
    }

    /**
     * Convert to session {@code model_map} shape expected by {@code StudioModelConfigs}
     * ({@code api_base}/{@code api_key}). This is the <strong>inner</strong> table only — hosts
     * must nest it under {@link #SESSION_LLM_EXTRA_CONFIGS_KEY} (see
     * {@link #toLlmExtraConfigsState()}).
     *
     * @return session model map
     */
    public Map<String, Object> toSessionModelMap() {
        final Map<String, Object> out = new LinkedHashMap<>();
        for (Entry e : models.values()) {
            final Map<String, Object> row = new LinkedHashMap<>();
            if (e.endpoint() != null && !e.endpoint().isBlank()) {
                row.put("api_base", e.endpoint());
                row.put("endpoint", e.endpoint());
            }
            if (e.apiKey() != null && !e.apiKey().isBlank()) {
                row.put("api_key", e.apiKey());
                row.put("apiKey", e.apiKey());
            }
            if (e.clientProvider() != null && !e.clientProvider().isBlank()) {
                row.put("client_provider", e.clientProvider());
            }
            if (!e.headers().isEmpty()) {
                row.put("custom_headers", e.headers());
            }
            final String requestModel = requestModels.get(e.modelId());
            if (requestModel != null && !requestModel.isBlank()) {
                // Studio model_service sends this as HTTP body "model"
                row.put("model_name", requestModel);
            }
            out.put(e.modelId(), row);
        }
        return out;
    }

    /**
     * Full Agent global-state patch for FEAT-031 Path A: {@code llm_extra_configs.model_map}.
     *
     * @return map suitable for {@link AgentSessionApi#updateState(Map)}
     */
    public Map<String, Object> toLlmExtraConfigsState() {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(SESSION_MODEL_MAP_KEY, toSessionModelMap());
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put(SESSION_LLM_EXTRA_CONFIGS_KEY, extra);
        return patch;
    }

    /**
     * Write model mapping onto Agent global state before Workflow invoke / A2A.
     *
     * <p>Timing: call after Agent session exists and before the request creates a Workflow
     * session (Agent→Workflow copies global state at Workflow session creation).
     *
     * <p>Merge semantics: deep-merge into existing {@code llm_extra_configs} — other keys under
     * that object are preserved; {@code model_map} entries are overlaid by model id (same id
     * replaced, distinct ids kept). Does <em>not</em> replace the entire Agent global state.
     *
     * @param session Agent session API (nullable — no-op)
     */
    public void applyToAgentSession(AgentSessionApi session) {
        if (session == null || models.isEmpty()) {
            return;
        }
        Map<String, Object> mergedExtra = new LinkedHashMap<>();
        Object existingRaw = session.getState(SESSION_LLM_EXTRA_CONFIGS_KEY);
        if (existingRaw instanceof Map<?, ?> existing) {
            existing.forEach((k, v) -> mergedExtra.put(String.valueOf(k), v));
        }
        Map<String, Object> modelMap = new LinkedHashMap<>();
        Object existingMap = mergedExtra.get(SESSION_MODEL_MAP_KEY);
        if (existingMap instanceof Map<?, ?> mm) {
            mm.forEach((k, v) -> modelMap.put(String.valueOf(k), v));
        }
        modelMap.putAll(toSessionModelMap());
        mergedExtra.put(SESSION_MODEL_MAP_KEY, modelMap);
        session.updateState(Map.of(SESSION_LLM_EXTRA_CONFIGS_KEY, mergedExtra));
    }

    /**
     * Collect model IDs referenced by IR <em>components</em> (same fields as Path-A writer).
     *
     * <p>Root {@code configs.model} / {@code configs.modelConfig} are not collected here. Callers that
     * need workflow-level inheritance must run {@link IrWorkflowAssembler#promoteWorkflowModelToAgentNodes}
     * first so inherited models appear on Agent / LLMReAct node configs.
     *
     * @param irData {@code Map<String, Object>} value
     * @return {@code Set<String>} result
     */
    @SuppressWarnings("unchecked")
    public static Set<String> collectModelNames(Map<String, Object> irData) {
        Set<String> out = new LinkedHashSet<>();
        if (irData == null) {
            return out;
        }
        Object comps = irData.get("components");
        if (!(comps instanceof List<?> list)) {
            return out;
        }
        for (Object raw : list) {
            if (!(raw instanceof Map<?, ?> m)) {
                continue;
            }
            Map<String, Object> node = (Map<String, Object>) m;
            Object configsObj = node.get("configs");
            if (!(configsObj instanceof Map<?, ?> cfgRaw)) {
                continue;
            }
            Map<String, Object> cfg = (Map<String, Object>) cfgRaw;
            addModelName(cfg.get("model"), out);
            addModelName(cfg.get("modelConfig"), out);
            addModelName(cfg.get("llm"), out);
            addModelName(cfg.get("llmConfig"), out);
            Object modelName = cfg.get("modelName");
            if (modelName != null) {
                String s = String.valueOf(modelName).trim();
                if (!s.isBlank()) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    /**
     * require resolved.
     *
     * @param modelNames {@code Set<String>} value
     */
    public void requireResolved(Set<String> modelNames) {
        if (modelNames == null || modelNames.isEmpty()) {
            return;
        }
        for (String name : modelNames) {
            if (name == null || name.isBlank()) {
                continue;
            }
            Entry e = models.get(name);
            if (e == null) {
                throw new IrAssembleException(
                        "IR_MODEL_MAPPING_MISSING",
                        "modelName '" + name + "' has no endpoint/apiKey mapping");
            }
            if (e.endpoint() == null || e.endpoint().isBlank()) {
                throw new IrAssembleException(
                        "IR_MODEL_MAPPING_MISSING",
                        "modelName '" + name + "' mapping missing endpoint");
            }
            if (e.apiKey() == null || e.apiKey().isBlank()) {
                throw new IrAssembleException(
                        "IR_MODEL_MAPPING_MISSING",
                        "modelName '" + name + "' mapping missing apiKey");
            }
        }
    }

    /**
     * filled placeholders.
     *
     * @param modelNames {@code Set<String>} value
     * @param endpoint String value
     * @param apiKey String value
     * @return IrModelMapping result
     */
    public static IrModelMapping filledPlaceholders(Set<String> modelNames, String endpoint, String apiKey) {
        return filledPlaceholders(modelNames, endpoint, apiKey, null);
    }

    /**
     * filled placeholders with the client provider.
     *
     * <p>Studio-exported IR LLM nodes carry a placeholder {@code model.modelType} (e.g.
     * {@code "LLM"}) which {@code StudioModelConfigs.resolveFromModelMap} uses verbatim as
     * the client provider when the model-map row omits {@code client_provider} — core then
     * rejects it ("unavailable model provider: LLM"). Host overlays must therefore fill the
     * provider alongside endpoint/apiKey (controller-ir demo: {@code LLM_MODEL_TYPE}).</p>
     *
     * @param modelNames {@code Set<String>} value
     * @param endpoint String value
     * @param apiKey String value
     * @param clientProvider client provider (may be null)
     * @return IrModelMapping result
     * @since 0.1.2
     */
    public static IrModelMapping filledPlaceholders(
            Set<String> modelNames, String endpoint, String apiKey, String clientProvider) {
        Map<String, Entry> m = new LinkedHashMap<>();
        if (modelNames != null) {
            for (String name : modelNames) {
                if (name == null || name.isBlank()) {
                    continue;
                }
                m.put(name.trim(), new Entry(name.trim(), endpoint, apiKey, clientProvider, Map.of()));
            }
        }
        return new IrModelMapping(m);
    }

    /**
     * add model name.
     *
     * @param modelNode Object value
     * @param out Set<String> value
     */
    @SuppressWarnings("unchecked")
    private static void addModelName(Object modelNode, Set<String> out) {
        if (modelNode == null) {
            return;
        }
        if (modelNode instanceof String s) {
            if (!s.isBlank()) {
                out.add(s.trim());
            }
            return;
        }
        if (!(modelNode instanceof Map<?, ?> map)) {
            return;
        }
        Map<String, Object> m = (Map<String, Object>) map;
        Object name = m.get("modelName");
        if (name == null) {
            name = m.get("model_name");
        }
        if (name == null) {
            name = m.get("name");
        }
        if (name == null && isStudioModelShape(m)) {
            name = m.get("id");
            if (name == null) {
                name = m.get("modelId");
            }
        }
        if (name != null) {
            String s = String.valueOf(name).trim();
            if (!s.isBlank()) {
                out.add(s);
            }
        }
        addModelName(m.get("model"), out);
    }

    /**
     * True when the map looks like Studio {@code configs.model}, not a wrapper such as {@code llm}.
     *
     * @param m candidate map
     * @return whether identity aliases {@code id} / {@code modelId} should be collected
     */
    private static boolean isStudioModelShape(Map<String, Object> m) {
        return m.containsKey("modelType")
                || m.containsKey("model_type")
                || m.containsKey("hyperParameters")
                || m.containsKey("extension")
                || m.containsKey("modelName")
                || m.containsKey("model_name");
    }

    /**
     * text.
     *
     * @param v JsonNode value
     * @param keys String... value
     * @return String result
     */
    private static String text(JsonNode v, String... keys) {
        for (String k : keys) {
            JsonNode n = v.get(k);
            if (n != null && n.isTextual() && !n.asText().isBlank()) {
                return n.asText().trim();
            }
            if (n != null && n.isNumber()) {
                return n.asText();
            }
        }
        return "";
    }

    /**
     * Read {@code custom_headers} ({@code {header: value}}) from a mapping entry.
     *
     * @param v mapping entry node
     * @return unmodifiable header map, empty when absent
     */
    private static Map<String, String> readHeaders(JsonNode v) {
        JsonNode headers = v.get("custom_headers");
        if (headers == null || !headers.isObject()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        headers.fields().forEachRemaining(e -> {
            JsonNode hv = e.getValue();
            if (hv != null && hv.isValueNode()) {
                String s = hv.asText().trim();
                if (!s.isEmpty()) {
                    out.put(e.getKey(), s);
                }
            }
        });
        return out.isEmpty() ? Map.of() : Map.copyOf(out);
    }

    /**
     * entry.
     *
     * @param modelId String value
     * @param endpoint String value
     * @param apiKey String value
     * @param clientProvider String value
     * @param headers custom request headers ({@code {header: value}})
     */
    public record Entry(
            String modelId, String endpoint, String apiKey, String clientProvider, Map<String, String> headers) {
        /**
         * Compatibility constructor without headers (headers empty).
         *
         * @param modelId model id
         * @param endpoint endpoint
         * @param apiKey api key
         * @param clientProvider provider
         */
        public Entry(String modelId, String endpoint, String apiKey, String clientProvider) {
            this(modelId, endpoint, apiKey, clientProvider, Map.of());
        }

        public Entry {
            modelId = modelId == null ? "" : modelId;
            endpoint = endpoint == null ? "" : endpoint;
            apiKey = apiKey == null ? "" : apiKey;
            clientProvider = clientProvider == null ? "" : clientProvider;
            headers = headers == null || headers.isEmpty() ? Map.of() : Map.copyOf(headers);
        }

        /**
         * Returns whether endpoint and apiKey are both non-blank.
         *
         * @return true when mapping is complete
         */
        public boolean isComplete() {
            return !endpoint.isBlank() && !apiKey.isBlank();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Entry that)) {
                return false;
            }
            return Objects.equals(modelId, that.modelId)
                    && Objects.equals(endpoint, that.endpoint)
                    && Objects.equals(apiKey, that.apiKey)
                    && Objects.equals(clientProvider, that.clientProvider)
                    && Objects.equals(headers, that.headers);
        }

        @Override
        public int hashCode() {
            return Objects.hash(modelId, endpoint, apiKey, clientProvider, headers);
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.a2a;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.application.workflow.WorkflowAgent;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.studio.dsl.ir.IrAssembleContext;
import com.openjiuwen.studio.dsl.ir.IrAssembleResult;
import com.openjiuwen.studio.dsl.ir.IrCrossCuttingConfig;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;
import com.openjiuwen.studio.dsl.ir.StudioIrSdk;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Assembles classpath Studio IR into a {@link WorkflowAgent} with in-memory LLM credentials.
 *
 * @since 0.1.1
 */
final class StudioIrBalanceAgentFactory {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final String AGENT_ID = "studio-dsl-balance-inquiry";
    private static final String PLACEHOLDER_MODEL = "__LLM_MODEL__";
    private static final String IR_RESOURCE = "/ir/balance_inquiry_ir.json";

    private StudioIrBalanceAgentFactory() {
        throw new AssertionError("no StudioIrBalanceAgentFactory instances");
    }

    /**
     * Loads balance-inquiry IR, patches model credentials in memory, returns agent + mapping.
     *
     * @param llm validated LLM properties
     * @return assembled WorkflowAgent and Path A mapping for session inject
     * @throws IOException if IR resource cannot be read
     * @throws IllegalStateException if IR resource missing or LLM not configured
     */
    static Assembled create(StudioDslLlmProperties llm) throws IOException {
        llm.requireConfigured();
        Map<String, Object> ir = loadIrMap(IR_RESOURCE);
        patchModel(ir, llm);
        Set<String> modelNames = IrModelMapping.collectModelNames(ir);
        IrModelMapping mapping = buildMapping(llm, modelNames);
        IrAssembleResult assembled =
                StudioIrSdk.loadResult(
                        ir,
                        IrAssembleContext.builder()
                                .workflowId(AGENT_ID)
                                .modelMapping(mapping)
                                .build());
        Workflow workflow = assembled.workflow();
        WorkflowAgent agent =
                StudioIrSdk.toWorkflowAgent(
                        workflow, AGENT_ID, "Studio IR balance inquiry + FEAT-002 A2A runtime");
        return new Assembled(agent, assembled.modelMapping(), assembled.crossCutting());
    }

    /**
     * Factory output: WorkflowAgent plus Path A mapping and cross-cutting config for the Handler.
     *
     * @param agent WorkflowAgent
     * @param modelMapping mapping from assemble
     * @param crossCutting assembled IR cross-cutting config
     */
    record Assembled(
            WorkflowAgent agent, IrModelMapping modelMapping, IrCrossCuttingConfig crossCutting) {
        // Factory product only — no extra members.
    }

    /**
     * Builds model mapping entries for all IR model names.
     *
     * @param llm LLM properties
     * @param modelNames model names collected from IR
     * @return resolved model mapping
     */
    private static IrModelMapping buildMapping(StudioDslLlmProperties llm, Set<String> modelNames) {
        Map<String, IrModelMapping.Entry> entries = new LinkedHashMap<>();
        for (String name : modelNames) {
            entries.put(
                    name,
                    new IrModelMapping.Entry(
                            name, llm.getApiBase(), llm.getApiKey(), llm.getProvider()));
        }
        IrModelMapping mapping = new IrModelMapping(entries);
        mapping.requireResolved(modelNames);
        return mapping;
    }

    /**
     * Patches LLM modelName / extension credentials on each component (in-memory only).
     *
     * @param ir IR map
     * @param llm LLM properties
     */
    @SuppressWarnings("unchecked")
    private static void patchModel(Map<String, Object> ir, StudioDslLlmProperties llm) {
        Object comps = ir.get("components");
        if (!(comps instanceof List<?> list)) {
            return;
        }
        for (Object raw : list) {
            patchOneComponent(raw, llm);
        }
    }

    /**
     * Patches one IR component if it declares a model config map.
     *
     * @param raw component map or other
     * @param llm LLM properties
     */
    @SuppressWarnings("unchecked")
    private static void patchOneComponent(Object raw, StudioDslLlmProperties llm) {
        if (!(raw instanceof Map<?, ?> nodeRaw)) {
            return;
        }
        Map<String, Object> node = (Map<String, Object>) nodeRaw;
        Object configsObj = node.get("configs");
        if (!(configsObj instanceof Map<?, ?>)) {
            return;
        }
        Map<String, Object> configs = (Map<String, Object>) configsObj;
        Object modelObj = configs.get("model");
        if (!(modelObj instanceof Map<?, ?>)) {
            return;
        }
        Map<String, Object> model = (Map<String, Object>) modelObj;
        Object name = model.get("modelName");
        if (PLACEHOLDER_MODEL.equals(String.valueOf(name)) || name == null) {
            model.put("modelName", llm.getModelName());
        }
        model.put("modelType", llm.getProvider());
        model.put("extension", buildExtension(model.get("extension"), llm));
    }

    /**
     * Builds model.extension map with api_key / api_base (never written to disk).
     *
     * @param existing existing extension or null
     * @param llm LLM properties
     * @return extension map
     */
    private static Map<String, Object> buildExtension(Object existing, StudioDslLlmProperties llm) {
        Map<String, Object> extension = new LinkedHashMap<>();
        if (existing instanceof Map<?, ?> ext) {
            ext.forEach((k, v) -> extension.put(String.valueOf(k), v));
        }
        extension.put("api_key", llm.getApiKey());
        extension.put("api_base", llm.getApiBase());
        return extension;
    }

    /**
     * Loads IR JSON from classpath.
     *
     * @param resource classpath resource path
     * @return IR map
     * @throws IOException if JSON parse fails
     * @throws IllegalStateException if resource missing
     */
    private static Map<String, Object> loadIrMap(String resource) throws IOException {
        try (InputStream in = StudioIrBalanceAgentFactory.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("missing classpath resource: " + resource);
            }
            return MAPPER.readValue(in, MAP_TYPE);
        }
    }
}

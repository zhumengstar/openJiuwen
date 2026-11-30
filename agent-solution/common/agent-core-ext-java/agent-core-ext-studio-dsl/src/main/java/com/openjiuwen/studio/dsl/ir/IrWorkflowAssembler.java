/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.core.workflow.component.ComponentAbility;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.adapter.control.StudioLoopGroupAssembler;
import com.openjiuwen.studio.dsl.exec.BranchRouteWiring;
import com.openjiuwen.studio.dsl.flowend.FlowEndEngine;
import com.openjiuwen.studio.dsl.nodes.FlowBranchNode;
import com.openjiuwen.studio.dsl.nodes.FlowIntentDetectionNode;
import com.openjiuwen.studio.dsl.nodes.FlowLoopNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Java counterpart of Python {@code IRConverter.build_openjiuwen_workflow_from_ir}: IR JSON →
 * executable {@link Workflow}.
 *
 * @since 0.1.1
 */
public final class IrWorkflowAssembler {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * map type.
     */
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    /**
     * Python {@code _SPECIAL_REF_ROOTS}: reference roots that never name a workflow component.
     */
    private static final Set<String> SPECIAL_REF_ROOTS =
            Set.of(
                    "query",
                    "sys",
                    "memory",
                    "conversationHistory",
                    "dialogueHistory",
                    "global",
                    "_env",
                    "_request");

    /**
     * Python {@code _OPEN_REFERENCE_TOKEN_PATTERN}: {@code ${path}} tokens in schema strings.
     */
    private static final Pattern SCHEMA_REF_TOKEN = Pattern.compile("\\$\\{([^{}]+)}");

    /**
     * Python {@code _REFERENCE_TOKEN_PATTERN}: bare {@code {path}} tokens with a valid ref path
     * charset (not preceded by {@code $}).
     */
    private static final Pattern BARE_SCHEMA_REF_TOKEN =
            Pattern.compile("(?<!\\$)\\{([a-zA-Z_][a-zA-Z0-9_.]*)}");

    /**
     * Creates a new IrWorkflowAssembler instance.
     */
    private IrWorkflowAssembler() {
        throw new AssertionError("no IrWorkflowAssembler instances");
    }

    /**
     * assemble.
     *
     * @param irData {@code Map<String, Object>} value
     * @param ctx IrAssembleContext value
     * @return Workflow result
     */
    public static Workflow assemble(Map<String, Object> irData, IrAssembleContext ctx) {
        return assembleResult(irData, ctx).workflow();
    }

    /**
     * 装配期校验（挂载/预检共用）：schema 校验 + 模型映射强校验。
     * 不构建可执行 Workflow 图；{@link #assembleResult} 首步调用本方法，保证同一校验语义。
     *
     * @param irData Map&lt;String, Object&gt; value
     * @param ctx IrAssembleContext value
     */
    public static void validate(Map<String, Object> irData, IrAssembleContext ctx) {
        IrSchemaValidator.validate(irData);
        Set<String> modelNames = IrModelMapping.collectModelNames(irData);
        IrModelMapping mapping =
                ctx.modelMapping() == null ? IrModelMapping.empty() : ctx.modelMapping();
        if (!modelNames.isEmpty()) {
            mapping.requireResolved(modelNames);
        }
    }

    /**
     * assemble result.
     *
     * @param irData {@code Map<String, Object>} value
     * @param ctx IrAssembleContext value
     * @return IrAssembleResult result
     */
    public static IrAssembleResult assembleResult(Map<String, Object> irData, IrAssembleContext ctx) {
        validate(irData, ctx);
        // Python IRConverter._convert_global_variable_refs: node_start.memory → MEMORY_VARIABLE
        IrStudioMemoryRefs.convertInPlace(irData);
        IrCrossCuttingConfig crossCutting = IrCrossCuttingAssembler.fromIr(irData);
        promoteWorkflowModelToAgentNodes(irData);
        ensureLlmNodeModels(irData);

        IrModelMapping mapping =
                ctx.modelMapping() == null ? IrModelMapping.empty() : ctx.modelMapping();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> components =
                irData.get("components") instanceof List<?> l
                        ? (List<Map<String, Object>>) (List<?>) l
                        : List.of();
        List<Map<String, Object>> connections = normalizeList(irData.get("connections"));
        Workflow workflow = createWorkflow(irData, ctx);
        ParallelAssemblyState state = prepareParallelAssembly(components, connections, ctx);

        registerParallelBarriers(state.registry(), state.parallelPlan(), state.laneSentinels());

        // L1#27 / oracle: single-component debug IR has no jiuwen.start — do not reject.
        wireComponents(
                new WireComponentsArgs(
                        workflow,
                        state.registry(),
                        state.nodeById(),
                        state.parallelPlan(),
                        crossCutting,
                        state.parallelStreamDoneInputs(),
                        state.laneSentinels(),
                        connections,
                        ctx));
        wireConnections(
                new WireConnectionsArgs(
                        workflow,
                        connections,
                        state.registry().componentById(),
                        state.loopBodyIds(),
                        state.nodeById(),
                        state.parallelPlan(),
                        crossCutting,
                        state.laneSentinels()));
        return new IrAssembleResult(workflow, crossCutting, mapping, ctx.nodeConfigBag());
    }

    /**
     * Copy workflow-level {@code configs.model} onto Agent / LLMReAct nodes that omit a node model.
     *
     * @param irData IR map; node configs maps are replaced when mutable
     */
    @SuppressWarnings("unchecked")
    static void promoteWorkflowModelToAgentNodes(Map<String, Object> irData) {
        if (irData == null) {
            return;
        }
        Object wfModel = workflowModelOf(irData);
        if (!presentModel(wfModel)) {
            return;
        }
        Object comps = irData.get("components");
        if (!(comps instanceof List<?> list)) {
            return;
        }
        for (Object raw : list) {
            if (raw instanceof Map<?, ?>) {
                attachWorkflowModelIfMissing((Map<String, Object>) raw, wfModel);
            }
        }
    }

    /**
     * Ensure LLM nodes have a nested {@code configs.model} (Python IRConverter llm arm).
     *
     * <ol>
     *   <li>If {@code model} missing and workflow has a model → inject it.
     *   <li>Else if {@code model} missing but flat {@code modelName} exists → nest into {@code model}.
     * </ol>
     *
     * <p>Does not change Agent promotion ({@link #promoteWorkflowModelToAgentNodes}).
     *
     * @param irData IR map; node configs maps are replaced when mutable
     */
    @SuppressWarnings("unchecked")
    static void ensureLlmNodeModels(Map<String, Object> irData) {
        if (irData == null) {
            return;
        }
        Object wfModel = workflowModelOf(irData);
        Object comps = irData.get("components");
        if (!(comps instanceof List<?> list)) {
            return;
        }
        for (Object raw : list) {
            if (raw instanceof Map<?, ?>) {
                fillLlmModelIfMissing((Map<String, Object>) raw, wfModel);
            }
        }
    }

    /**
     * Workflow-level Studio model block.
     *
     * @param irData IR map
     * @return {@code configs.model} or {@code configs.modelConfig}
     */
    private static Object workflowModelOf(Map<String, Object> irData) {
        Map<String, Object> root = mapOf(irData.get("configs"));
        Object model = root.get("model");
        return presentModel(model) ? model : root.get("modelConfig");
    }

    /**
     * Attach workflow model onto an Agent node that has no local model block.
     *
     * @param node IR component
     * @param wfModel workflow model value
     */
    @SuppressWarnings("unchecked")
    private static void attachWorkflowModelIfMissing(Map<String, Object> node, Object wfModel) {
        if (!IrComponentFactory.isAgent(stringVal(node.get("type")).orElse(""))) {
            return;
        }
        Map<String, Object> cfg = node.get("configs") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m)
                : new LinkedHashMap<>();
        if (hasNodeStudioModel(cfg)) {
            return;
        }
        cfg.put("model", wfModel);
        try {
            node.put("configs", cfg);
        } catch (UnsupportedOperationException ignored) {
            return;
        }
    }

    /**
     * Fill LLM {@code configs.model} from workflow model or flat IR fields.
     *
     * @param node IR component
     * @param wfModel workflow model value (may be absent)
     */
    @SuppressWarnings("unchecked")
    private static void fillLlmModelIfMissing(Map<String, Object> node, Object wfModel) {
        if (!IrComponentFactory.isLlm(stringVal(node.get("type")).orElse(""))) {
            return;
        }
        Map<String, Object> cfg = node.get("configs") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m)
                : new LinkedHashMap<>();
        // Python: if global_model and "model" not in configs
        if (presentModel(cfg.get("model"))) {
            return;
        }
        if (presentModel(wfModel)) {
            cfg.put("model", wfModel);
            writeNodeConfigs(node, cfg);
            return;
        }
        // Python: elif "model" not in configs and "modelName" in configs → nest flat fields
        if (!cfg.containsKey("modelName")) {
            return;
        }
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("modelName", cfg.remove("modelName"));
        nested.put(
                "modelType",
                cfg.containsKey("modelType") ? cfg.remove("modelType") : "chat");
        nested.put(
                "hyperParameters",
                cfg.containsKey("hyperParameters")
                        ? cfg.remove("hyperParameters")
                        : Map.of());
        nested.put(
                "extension",
                cfg.containsKey("extension") ? cfg.remove("extension") : Map.of());
        cfg.put("model", nested);
        writeNodeConfigs(node, cfg);
    }

    /**
     * Replace node configs when the component map is mutable.
     *
     * @param node IR component
     * @param cfg new configs
     */
    private static void writeNodeConfigs(Map<String, Object> node, Map<String, Object> cfg) {
        try {
            node.put("configs", cfg);
        } catch (UnsupportedOperationException ignored) {
            // Immutable component map — skip silently (same as agent promote path).
        }
    }

    /**
     * Whether the node already carries a Studio model block.
     *
     * @param cfg node configs
     * @return true when model / modelConfig / llm.model is present
     */
    private static boolean hasNodeStudioModel(Map<String, Object> cfg) {
        if (presentModel(cfg.get("model")) || presentModel(cfg.get("modelConfig"))) {
            return true;
        }
        return presentModel(mapOf(cfg.get("llm")).get("model"));
    }

    /**
     * Whether a Studio model value is a usable declaration (non-blank string or non-empty map).
     *
     * @param raw model value
     * @return true when present
     */
    private static boolean presentModel(Object raw) {
        if (raw == null) {
            return false;
        }
        if (raw instanceof String s) {
            return !s.isBlank();
        }
        return !(raw instanceof Map<?, ?> m) || !m.isEmpty();
    }

    /**
     * parallel assembly state.
     *
     * @param nodeById Map<String, Map<String, Object>> value
     * @param loopBodyIds Set<String> value
     * @param parallelPlan ParallelJoinPlan value
     * @param registry ComponentRegistry value
     * @param parallelStreamDoneInputs Map<String, Map<String, Object>> value
     * @param laneSentinels Map<String, String> value
     * @return record result
     */
    private record ParallelAssemblyState(
            Map<String, Map<String, Object>> nodeById,
            Set<String> loopBodyIds,
            ParallelJoinPlan parallelPlan,
            ComponentRegistry registry,
            Map<String, Map<String, Object>> parallelStreamDoneInputs,
            Map<String, String> laneSentinels) {}

    /**
     * create workflow.
     *
     * @param irData Map<String, Object> value
     * @param ctx IrAssembleContext value
     * @return Workflow result
     */
    private static Workflow createWorkflow(Map<String, Object> irData, IrAssembleContext ctx) {
        String wfId = stringVal(irData.get("workflowId")).orElse(null);
        if (wfId == null || wfId.isBlank()) {
            wfId = ctx.workflowId();
        }
        String name = firstNonBlank(
                stringVal(irData.get("workflowName")).orElse(null),
                stringVal(irData.get("workflowId")).orElse(null),
                wfId)
                .orElse(null);
        String version = stringVal(irData.get("workflowVersion")).orElse("");
        String description = stringVal(irData.get("description")).orElse("");
        return new Workflow(new WorkflowCard(
                wfId,
                name == null ? wfId : name,
                version == null ? "" : version,
                description == null ? "" : description));
    }

    /**
     * prepare parallel assembly.
     *
     * @param components List<Map<String, Object>> value
     * @param connections List<Map<String, Object>> value
     * @param ctx IrAssembleContext value
     * @return ParallelAssemblyState result
     */
    private static ParallelAssemblyState prepareParallelAssembly(
            List<Map<String, Object>> components,
            List<Map<String, Object>> connections,
            IrAssembleContext ctx) {
        Map<String, Map<String, Object>> nodeById = new LinkedHashMap<>();
        for (Map<String, Object> node : components) {
            stringVal(node.get("id")).ifPresent(id -> nodeById.put(id, node));
        }
        Set<String> loopBodyIds = collectLoopBodyIds(components, nodeById);
        ParallelJoinPlan parallelPlan = ParallelJoinPlan.build(connections, nodeById);
        ComponentRegistry registry =
                registerRootComponents(
                        new RegisterRootArgs(components, nodeById, connections, loopBodyIds, parallelPlan, ctx));
        Set<String> streamSourceIds = collectStreamSourceIds(components);
        Map<String, Map<String, Object>> parallelStreamDoneInputs =
                collectParallelStreamDoneInputs(connections, nodeById, parallelPlan, streamSourceIds);
        Map<String, String> laneSentinels =
                parallelPlan.detectMixedLaneSentinels(
                        parallelStreamDoneInputs.keySet(), streamSourceIds);
        return new ParallelAssemblyState(
                nodeById, loopBodyIds, parallelPlan, registry, parallelStreamDoneInputs, laneSentinels);
    }

    /**
     * register parallel barriers.
     *
     * @param registry ComponentRegistry value
     * @param parallelPlan ParallelJoinPlan value
     * @param laneSentinels Map<String, String> value
     */
    private static void registerParallelBarriers(
            ComponentRegistry registry, ParallelJoinPlan parallelPlan, Map<String, String> laneSentinels) {
        for (String doneId : parallelPlan.doneNodes()) {
            registry.componentById().putIfAbsent(doneId, new ParallelLaneDoneComponent());
        }
        for (Map.Entry<String, String> e : laneSentinels.entrySet()) {
            registry.componentById().putIfAbsent(e.getValue(), new MixedLaneSentinelComponent());
        }
    }

    /**
     * assemble json.
     *
     * @param json String value
     * @param ctx IrAssembleContext value
     * @return Workflow result
     */
    public static Workflow assembleJson(String json, IrAssembleContext ctx) {
        try {
            Map<String, Object> ir = MAPPER.readValue(json, MAP_TYPE);
            return assemble(ir, ctx);
        } catch (IrAssembleException e) {
            throw e;
        } catch (IOException e) {
            throw new IrAssembleException("IR_INVALID", "cannot parse IR JSON", e);
        }
    }

    /**
     * assemble bytes.
     *
     * @param bytes byte[] value
     * @param ctx IrAssembleContext value
     * @return Workflow result
     */
    public static Workflow assembleBytes(byte[] bytes, IrAssembleContext ctx) {
        try {
            Map<String, Object> ir = MAPPER.readValue(bytes, MAP_TYPE);
            return assemble(ir, ctx);
        } catch (IrAssembleException e) {
            throw e;
        } catch (IOException e) {
            throw new IrAssembleException("IR_INVALID", "cannot parse IR bytes", e);
        }
    }

    private record RegisterRootArgs(
            List<Map<String, Object>> components,
            Map<String, Map<String, Object>> nodeById,
            List<Map<String, Object>> connections,
            Set<String> loopBodyIds,
            ParallelJoinPlan parallelPlan,
            IrAssembleContext ctx) {}

    /**
     * register root components.
     *
     * @param args RegisterRootArgs value
     * @return ComponentRegistry result
     */
    private static ComponentRegistry registerRootComponents(RegisterRootArgs args) {
        Map<String, WorkflowComponent> componentById = new LinkedHashMap<>();
        String startId = null;
        String endId = null;
        for (Map<String, Object> node : args.components()) {
            String id = stringVal(node.get("id")).orElse(null);
            String type = stringVal(node.get("type")).orElse(null);
            if (id == null || type == null) {
                // Defensive — IrSchemaValidator already requires id/type.
                throw new IrAssembleException(
                        "IR_REQUIRED_FIELD", "component missing id or type after validation");
            }
            if (args.loopBodyIds().contains(id)) {
                // Body nodes — including nested jiuwen.loop — are owned by the outer
                // LoopGroup via createLoopBodyComponent; skip root registration.
                continue;
            }
            WorkflowComponent comp =
                    createComponent(
                            node, args.nodeById(), args.connections(), args.parallelPlan(), args.ctx());
            componentById.put(id, comp);
            if (IrComponentFactory.isStart(type)) {
                startId = id;
            }
            if (IrComponentFactory.isEnd(type)) {
                endId = id;
            }
        }
        return new ComponentRegistry(componentById, startId, endId);
    }

    private record WireComponentsArgs(
            Workflow workflow,
            ComponentRegistry registry,
            Map<String, Map<String, Object>> nodeById,
            ParallelJoinPlan parallelPlan,
            IrCrossCuttingConfig crossCutting,
            Map<String, Map<String, Object>> parallelStreamDoneInputs,
            Map<String, String> laneSentinels,
            List<Map<String, Object>> connections,
            IrAssembleContext ctx) {
        // Connections drive end stream-in vs batch-only setEndComp wiring.
    }

    private record WireRoleSets(
            String startId, String endId, Set<String> joinTargets, Set<String> doneNodes, Set<String> sentinelIds) {
        // Role sets for start/end/join/done/sentinel wiring.
    }

    /**
     * wire components.
     *
     * @param args WireComponentsArgs value
     */
    private static void wireComponents(WireComponentsArgs args) {
        WireRoleSets roles =
                new WireRoleSets(
                        args.registry().startId(),
                        args.registry().endId(),
                        args.parallelPlan().joinTargets(),
                        args.parallelPlan().doneNodes(),
                        new LinkedHashSet<>(args.laneSentinels().values()));
        for (Map.Entry<String, WorkflowComponent> e : args.registry().componentById().entrySet()) {
            wireOneComponent(args, roles, e.getKey(), e.getValue());
        }
    }

    private static void wireOneComponent(
            WireComponentsArgs args, WireRoleSets roles, String id, WorkflowComponent comp) {
        Workflow workflow = args.workflow();
        if (roles.doneNodes().contains(id)) {
            addDoneComponent(workflow, id, comp, args.parallelStreamDoneInputs());
            return;
        }
        if (roles.sentinelIds().contains(id)) {
            addSentinelComponent(workflow, id, comp);
            return;
        }
        Map<String, Object> node = args.nodeById().get(id);
        if (node != null && IrComponentFactory.isSubWorkflow(String.valueOf(node.get("type")))) {
            wireSubWorkflowComponent(args, id, comp, node, roles.joinTargets().contains(id));
            return;
        }
        Object inputsSchema = IrMemoryAwareInputs.wrapIfNeeded(
                resolveRawInputs(comp, node), args.ctx().scopePrefix());
        // Align Python IRConverter._add_component: never pass IR outputs as outputs_schema
        // for normal nodes. Studio outputs are canvas placeholders; Core getBySchema treats
        // plain string leaves as literals and would wipe the invoke bag (#355 / mixed).
        boolean waitForAll = roles.joinTargets().contains(id);
        if (roles.startId() != null && roles.startId().equals(id)) {
            // Align Python IRConverter.set_start_comp(inputs_schema=... only):
            // do not pass IR placeholder outputs_schema (would wipe start payload).
            workflow.setStartComp(id, comp, buildStartInputsSchema(node), null);
        } else if (roles.endId() != null && roles.endId().equals(id)) {
            wireEndComponent(args, id, comp, inputsSchema);
        } else if (!streamAbilities(node).isEmpty()) {
            // Python _add_component: LLM types with configs.stream (non-JSON responseFormat)
            // and _STREAMING_API_TYPES with configs.streaming → comp_ability=[STREAM].
            // Signature: (id, comp, waitForAll, inputs, outputs, streamIn, streamOut, abilities)
            workflow.addWorkflowComp(
                    id,
                    comp,
                    waitForAll,
                    inputsSchema,
                    null,
                    null,
                    null,
                    streamAbilities(node));
        } else if (waitForAll) {
            workflow.addWorkflowComp(id, comp, inputsSchema, null, Boolean.TRUE);
        } else {
            workflow.addWorkflowComp(id, comp, inputsSchema, null);
        }
    }

    /**
     * Build the raw inputs schema of a component: converted IR inputs, branch-condition
     * augmentation for {@link FlowBranchNode}, and the End {@code #end_} output-reference
     * injection for {@code jiuwen.end} nodes.
     *
     * @param comp component under wiring
     * @param node IR node map (may be null)
     * @return raw inputs schema (may be null)
     */
    private static Map<String, Object> resolveRawInputs(
            WorkflowComponent comp, Map<String, Object> node) {
        Map<String, Object> rawInputs =
                convertSchema(node == null ? null : node.get("inputs")).orElse(null);
        if (comp instanceof FlowBranchNode && node != null) {
            rawInputs = BranchConditionInputs.augment(rawInputs, node);
        }
        if (node != null && IrComponentFactory.isEnd(String.valueOf(node.get("type")))) {
            rawInputs = augmentEndOutputRefs(rawInputs, node);
        }
        return rawInputs;
    }

    /**
     * Registers a parallel-lane sentinel component (STREAM ability, no wait-for-all).
     *
     * @param workflow workflow under assembly
     * @param id sentinel component id
     * @param comp sentinel component
     */
    private static void addSentinelComponent(Workflow workflow, String id, WorkflowComponent comp) {
        workflow.addWorkflowComp(
                id, comp, null, null, Boolean.FALSE, null, null,
                List.of(ComponentAbility.STREAM));
    }

    /**
     * Abilities for an IR node, mirroring Python {@code IRConverter._add_component}:
     * LLM nodes with {@code configs.stream} (except JSON response format) and streaming
     * API/Agent nodes with {@code configs.streaming} register {@code STREAM}, so the workflow
     * (or loop group) invokes {@code stream()} instead of {@code invoke()}.
     *
     * @param node IR node (may be null)
     * @return core abilities (empty for batch-only nodes)
     */
    private static List<ComponentAbility> streamAbilities(Map<String, Object> node) {
        if (node == null) {
            return List.of();
        }
        String type = IrComponentFactory.normalizeType(stringVal(node.get("type")).orElse(""));
        Map<String, Object> configs = mapOf(node.get("configs"));
        if (isLlmStreamSourceType(type) && truthy(configs.get("stream")) && !isJsonResponseFormat(configs)) {
            return List.of(ComponentAbility.STREAM);
        }
        if (isStreamingApiType(type) && truthy(configs.get("streaming"))) {
            return List.of(ComponentAbility.STREAM);
        }
        return List.of();
    }

    /**
     * Wire a nested workflow node: flatten Studio {@code systemFields.query} to a top-level
     * {@code query} schema (child start reads {@code ${query}}) and skip placeholder outputs.
     *
     * @param args wiring context (parent workflow and assemble context)
     * @param id component id
     * @param comp lazy sub-workflow component
     * @param node IR node
     * @param waitForAll whether this node is a parallel join
     */
    private static void wireSubWorkflowComponent(
            WireComponentsArgs args,
            String id,
            WorkflowComponent comp,
            Map<String, Object> node,
            boolean waitForAll) {
        Object inputsSchema = IrMemoryAwareInputs.wrapIfNeeded(
                buildSubWorkflowInputsSchema(node), args.ctx().scopePrefix());
        if (waitForAll) {
            args.workflow().addWorkflowComp(id, comp, inputsSchema, null, Boolean.TRUE);
            return;
        }
        args.workflow().addWorkflowComp(id, comp, inputsSchema, null);
    }

    /**
     * Build composite {@code inputs_schema} like Python
     * {@code _convert_schema(node.get("inputs"))}.
     *
     * <p>Keep {@code inputs.userFields} (e.g. {@code last_user_input}) so
     * Studio refs resolve; still set top-level {@code query} for flatten.
     *
     * @param node IR composite node
     * @return core inputs schema
     */
    static Map<String, Object> buildSubWorkflowInputsSchema(
            final Map<String, Object> node) {
        final Object rawInputs = node == null ? null : node.get("inputs");
        final Map<String, Object> schema =
                new LinkedHashMap<>(
                        convertSchema(rawInputs).orElseGet(LinkedHashMap::new));
        // Always set query for child start ${query}.
        schema.put("query", subWorkflowQueryRef(node));
        schema.putIfAbsent("sys", "${sys}");
        schema.putIfAbsent("global_variables", "${global_variables}");
        return schema;
    }

    /**
     * Resolve the query mapping for a composite node.
     *
     * @param node IR node
     * @return schema value (ref or literal)
     */
    private static String subWorkflowQueryRef(Map<String, Object> node) {
        if (node == null) {
            return "${query}";
        }
        String fromInputs = queryFromInputsMap(node.get("inputs"));
        if (!fromInputs.isBlank()) {
            return fromInputs;
        }
        String fromConfigs = queryFromFieldDefs(node);
        if (!fromConfigs.isBlank()) {
            return fromConfigs;
        }
        return "${query}";
    }

    /**
     * Read query from {@code inputs.query} or {@code inputs.systemFields.query}.
     *
     * @param inputs raw inputs map
     * @return query ref or empty
     */
    private static String queryFromInputsMap(Object inputs) {
        if (!(inputs instanceof Map<?, ?> in)) {
            return "";
        }
        String top = stringifySchemaValue(in.get("query"));
        if (!top.isBlank()) {
            return top;
        }
        Object sf = in.get("systemFields");
        if (sf instanceof Map<?, ?> sm) {
            return stringifySchemaValue(sm.get("query"));
        }
        return "";
    }

    /**
     * Read query {@code value} from {@code configs.systemFields.inputs}.
     *
     * @param node IR node
     * @return query ref or empty
     */
    private static String queryFromFieldDefs(Map<String, Object> node) {
        Object configsObj = node.get("configs");
        if (!(configsObj instanceof Map<?, ?> configs)) {
            return "";
        }
        Object sfObj = configs.get("systemFields");
        if (!(sfObj instanceof Map<?, ?> sf)) {
            return "";
        }
        Object inputsObj = sf.get("inputs");
        if (!(inputsObj instanceof List<?> inputs)) {
            return "";
        }
        return queryValueFromDefs(inputs);
    }

    /**
     * First non-blank {@code value} on a query field definition.
     *
     * @param inputs field defs
     * @return value or empty
     */
    private static String queryValueFromDefs(List<?> inputs) {
        for (Object item : inputs) {
            if (!(item instanceof Map<?, ?> field)) {
                continue;
            }
            if (!"query".equals(String.valueOf(field.get("id")))) {
                continue;
            }
            String value = stringifySchemaValue(field.get("value"));
            if (!value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    /**
     * Stringify a schema slot; null becomes empty.
     *
     * @param raw value
     * @return text
     */
    private static String stringifySchemaValue(Object raw) {
        return raw == null ? "" : String.valueOf(raw);
    }

    /**
     * Merge a {@code jiuwen.end} node's declared {@code outputs.userFields} references into
     * its inputs schema with the {@link FlowEndEngine#OUTPUT_PREFIX} prefix. Aligns Python
     * {@code IRConverter._create_component/_add_component}: the End component uses these
     * {@code #end_} entries to know which fields to include in the response — without them
     * an outputs-declared End (e.g. the intent workflow's {@code intent_id}) never reaches
     * the end frame {@code user_fields} (#439). List-shaped inputs userFields get appended
     * key strings; dict-shaped get {@code #end_} keys mapped to the original references.
     *
     * @param rawInputs converted IR inputs schema (may be null)
     * @param node IR end node map
     * @return merged inputs schema, or the original when nothing to merge
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> augmentEndOutputRefs(
            Map<String, Object> rawInputs, Map<String, Object> node) {
        Map<String, Object> outputs = convertSchema(node.get("outputs")).orElse(null);
        if (outputs == null) {
            return rawInputs;
        }
        Object outputUserFields = outputs.get("userFields");
        if (!(outputUserFields instanceof Map<?, ?> outFields) || outFields.isEmpty()) {
            return rawInputs;
        }
        Map<String, Object> inputs =
                rawInputs != null ? new LinkedHashMap<>(rawInputs) : new LinkedHashMap<>();
        Object inputsUserFields = inputs.get("userFields");
        if (inputsUserFields instanceof List<?> list) {
            List<Object> merged = new ArrayList<>(list);
            for (Object key : outFields.keySet()) {
                merged.add(FlowEndEngine.OUTPUT_PREFIX + key);
            }
            inputs.put("userFields", merged);
        } else if (inputsUserFields instanceof Map<?, ?> dict) {
            Map<String, Object> merged = new LinkedHashMap<>((Map<String, Object>) dict);
            for (Map.Entry<?, ?> entry : outFields.entrySet()) {
                merged.put(FlowEndEngine.OUTPUT_PREFIX + entry.getKey(), entry.getValue());
            }
            inputs.put("userFields", merged);
        } else if (inputsUserFields == null) {
            Map<String, Object> merged = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : outFields.entrySet()) {
                merged.put(FlowEndEngine.OUTPUT_PREFIX + entry.getKey(), entry.getValue());
            }
            inputs.put("userFields", merged);
        } else {
            // Oracle: userFields of neither list nor dict shape stays untouched.
            return rawInputs;
        }
        return inputs;
    }

    /**
     * Wire end node into {@link Workflow#setEndComp}. Aligns Python {@code IRConverter}
     * pending_end: {@code isStreamOut} sets {@code response_mode=streaming}; batch-only ends
     * pass {@code inputs_schema} (STREAM ability); stream-in ends pass
     * {@code stream_inputs_schema} (TRANSFORM) plus an empty batch schema so STREAM remains
     * callable on {@code Workflow.invoke} / A2A (avoids TRANSFORM-only silent skip).
     *
     * @param args assemble wiring args
     * @param id end component id
     * @param comp end component
     * @param inputsSchema converted IR inputs schema (Map or memory-aware Function; may be null)
     */
    private static void wireEndComponent(
            WireComponentsArgs args,
            String id,
            WorkflowComponent comp,
            Object inputsSchema) {
        Workflow workflow = args.workflow();
        // Align Python set_end_comp: end never gets outputs_schema (placeholder wipes result).
        if (!args.crossCutting().isStreamEnabled(id)) {
            workflow.setEndComp(id, comp, inputsSchema, null);
            return;
        }
        boolean hasIncomingStream =
                hasIncomingStreamEdge(
                        id, args.connections(), args.nodeById(), args.crossCutting());
        if (hasIncomingStream) {
            // Python IRConverter (pending_end / isStreamOut): set_end_comp(node, stream_inputs_schema=
            // inputs_schema, response_mode="streaming") — no batch inputs_schema. Passing an empty
            // batch schema additionally registered STREAM, whose unresolved inputs made the End
            // template render the missing placeholder ("$result") instead of the streamed LLM
            // answer (dryrun case66 chatwlk).
            Object streamSchema = inputsSchema == null ? Map.of() : inputsSchema;
            workflow.setEndComp(id, comp, null, null, streamSchema, null, "streaming");
        } else {
            workflow.setEndComp(id, comp, inputsSchema, null, null, null, "streaming");
        }
    }

    /**
     * Returns true when any IR connection into {@code endId} is a stream edge.
     *
     * @param endId end component id
     * @param connections IR connections
     * @param nodeById component id → node map
     * @param crossCutting cross-cutting stream flags
     * @return whether end has an incoming stream edge
     */
    private static boolean hasIncomingStreamEdge(
            String endId,
            List<Map<String, Object>> connections,
            Map<String, Map<String, Object>> nodeById,
            IrCrossCuttingConfig crossCutting) {
        if (endId == null || connections == null || connections.isEmpty()) {
            return false;
        }
        for (Map<String, Object> conn : connections) {
            Map<String, Object> source = mapOf(conn.get("source"));
            Map<String, Object> target = mapOf(conn.get("target"));
            String src = stringVal(source.get("componentId")).orElse(null);
            String tgt = stringVal(target.get("componentId")).orElse(null);
            if (endId.equals(tgt) && isStreamEdge(src, tgt, nodeById, crossCutting)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Registers a parallel lane-done component. Stream dones wait for all inputs; invoke dones
     * do not, so mutually exclusive branch arms that share one lane-done can release when only
     * the taken arm runs.
     *
     * @param workflow workflow under assembly
     * @param id lane-done component id
     * @param comp lane-done component
     * @param parallelStreamDoneInputs stream schema by done id (empty entry means invoke done)
     */
    private static void addDoneComponent(
            Workflow workflow,
            String id,
            WorkflowComponent comp,
            Map<String, Map<String, Object>> parallelStreamDoneInputs) {
        Map<String, Object> streamSchema = parallelStreamDoneInputs.get(id);
        if (streamSchema != null) {
            // Python _ParallelTransformLaneDoneComponent: wait_for_all=True (multi stream OR/AND).
            workflow.addWorkflowComp(
                    id,
                    comp,
                    Boolean.TRUE,
                    null,
                    null,
                    streamSchema,
                    null,
                    List.of(ComponentAbility.TRANSFORM));
        } else {
            // Python _ParallelInvokeLaneDoneComponent: no wait_for_all. Mutually exclusive
            // branch arms that share one lane-done must release on the arm that actually runs.
            workflow.addWorkflowComp(id, comp, Map.of(), Boolean.FALSE);
        }
    }

    /**
     * create component.
     *
     * @param node Map<String, Object> value
     * @param nodeById Map<String, Map<String, Object>> value
     * @param connections List<Map<String, Object>> value
     * @param parallelPlan ParallelJoinPlan value
     * @param ctx IrAssembleContext value
     * @return WorkflowComponent result
     */
    private static WorkflowComponent createComponent(
            Map<String, Object> node,
            Map<String, Map<String, Object>> nodeById,
            List<Map<String, Object>> connections,
            ParallelJoinPlan parallelPlan,
            IrAssembleContext ctx) {
        String id = stringVal(node.get("id")).orElse(null);
        String type = stringVal(node.get("type")).orElse(null);
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = node.get("configs") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m)
                : new LinkedHashMap<>();
        IrNodeDeclarations decl = IrNodeDeclarations.of(node);
        // Python IRConverter._create_component: canvas name lands in configs when absent.
        decl.injectNameInto(configs);
        // Python IRConverter._create_component: streamTransform frames carry the IR node type.
        IrComponentFactory.injectStreamTransformNodeType(type, configs);

        if (IrComponentFactory.isLoop(type)) {
            FlowLoopNode loop =
                    createLoopComponent(
                            id,
                            configs,
                            new LoopNodeSources(nodeById, connections, decl.outputs()),
                            ctx);
            loop.bindAssembledConfigs(configs);
            loop.refreshAssembledProjection();
            ctx.recordNodeConfig(id, loop.assembledConfigs());
            return loop;
        }
        if (IrComponentFactory.isSubWorkflow(type)) {
            WorkflowComponent sub = createSubWorkflowComponent(id, configs, ctx);
            ctx.recordNodeConfig(id, AbstractStudioNode.projectConfigs(configs));
            return sub;
        }
        WorkflowComponent simple = IrComponentFactory.createSimple(id, type, configs, decl, ctx);
        if (simple instanceof AbstractStudioNode studio) {
            // Projection comes from the node's held/parsed configs (fromConfigs already bound).
            studio.refreshAssembledProjection();
            ctx.recordNodeConfig(id, studio.assembledConfigs());
        } else {
            ctx.recordNodeConfig(id, AbstractStudioNode.projectConfigs(configs));
        }
        if (simple instanceof FlowIntentDetectionNode || simple instanceof FlowBranchNode) {
            registerConditionalRoutes(simple, id, connections, parallelPlan, configs);
        }
        return simple;
    }

    /**
     * register conditional routes.
     *
     * @param component WorkflowComponent value
     * @param sourceId String value
     * @param connections List<Map<String, Object>> value
     * @param parallelPlan ParallelJoinPlan value
     * @param configs source node configs (carrying the branches declaration)
     */
    private static void registerConditionalRoutes(
            WorkflowComponent component,
            String sourceId,
            List<Map<String, Object>> connections,
            ParallelJoinPlan parallelPlan,
            Map<String, Object> configs) {
        Map<String, List<String>> byBranch = BranchRouteWiring.groupTargets(sourceId, connections);
        List<String> ordered = new ArrayList<>(byBranch.keySet());
        ordered.sort(BranchRouteWiring.registrationOrder(sourceId, configs));
        for (String branchId : ordered) {
            List<String> rawTargets = byBranch.get(branchId);
            List<String> effective = new ArrayList<>();
            for (String tgt : rawTargets) {
                String done =
                        parallelPlan == null
                                ? null
                                : parallelPlan.rewriteTarget(sourceId, tgt, branchId).orElse(null);
                effective.add(done != null ? done : tgt);
            }
            if (component instanceof FlowBranchNode branch) {
                branch.registerRoute(branchId, effective);
            } else if (component instanceof FlowIntentDetectionNode intent) {
                for (String tgt : effective) {
                    intent.addBranch(branchId, tgt, branchId);
                }
            } else {
                continue;
            }
        }
    }

    /** Loop node sources: IR nodes by id, top-level connections, node-level {@code outputs} declaration. */
    private record LoopNodeSources(
            Map<String, Map<String, Object>> nodeById,
            List<Map<String, Object>> connections,
            Object declaredOutputs) {}

    /**
     * Whether the node declares a JSON response format (Python {@code _add_component} skips
     * STREAM for {@code responseFormat.type == "json"}).
     *
     * @param configs node configs
     * @return true for JSON response format
     */
    private static boolean isJsonResponseFormat(Map<String, Object> configs) {
        Object responseFormat = configs.get("responseFormat");
        if (!(responseFormat instanceof Map<?, ?> format)) {
            return false;
        }
        return "json".equalsIgnoreCase(stringVal(format.get("type")).orElse(""));
    }

    /**
     * create loop component.
     *
     * @param loopId String value
     * @param configs Map<String, Object> value
     * @param sources IR nodes by id, top-level connections and node-level {@code outputs} declaration
     * @param ctx IrAssembleContext value
     * @return FlowLoopNode result
     */
    private static FlowLoopNode createLoopComponent(
            String loopId,
            Map<String, Object> configs,
            LoopNodeSources sources,
            IrAssembleContext ctx) {
        Map<String, Map<String, Object>> nodeById = sources.nodeById();
        List<Map<String, Object>> connections = sources.connections();
        List<String> bodyIds = stringList(configs.get("loopBody"));
        if (bodyIds.isEmpty()) {
            bodyIds = stringList(configs.get("loop_body"));
        }
        List<StudioLoopGroupAssembler.OrderedLoopBodyChild> body = new ArrayList<>();
        Set<String> bodyIdSet = new HashSet<>(bodyIds);
        for (String bid : bodyIds) {
            Map<String, Object> bodyNode = nodeById.get(bid);
            if (bodyNode == null) {
                throw new IrAssembleException("IR_INVALID", "loop body node missing: " + bid);
            }
            WorkflowComponent bodyComp =
                    createLoopBodyComponent(bid, bodyNode, nodeById, connections, ctx);
            Map<String, Object> inputsSchema = convertSchema(bodyNode.get("inputs")).orElse(null);
            body.add(new StudioLoopGroupAssembler.OrderedLoopBodyChild(
                    bid,
                    new StudioLoopGroupAssembler.LoopBodyChild(
                            bodyComp, inputsSchema, streamAbilities(bodyNode))));
        }
        // Wire body→body edges via a copy only — do not put derived keys into held configs.
        Map<String, Object> wireConfigs =
                buildLoopWireConfigs(
                        configs,
                        new LoopWireScope(loopId, bodyIds, bodyIdSet, nodeById, connections));
        return IrComponentFactory.createLoop(loopId, wireConfigs, body, ctx, sources.declaredOutputs());
    }

    /** Loop wiring scope: loop id, body ids and IR graph shared by wire-config derivation steps. */
    private record LoopWireScope(
            String loopId,
            List<String> bodyIds,
            Set<String> bodyIdSet,
            Map<String, Map<String, Object>> nodeById,
            List<Map<String, Object>> connections) {}

    /**
     * Builds the configs map used for loop graph wiring: body→body edges plus the auto-detected
     * loop start/end nodes, derived into a <em>copy</em> so the caller's held configs map is never
     * mutated ({@code nodeConfigs} stays aligned with the IR declaration).
     *
     * @param configs IR loop configs (not mutated)
     * @param scope loop wiring scope (loop id, body ids, IR graph)
     * @return copy suitable for {@link StudioLoopGroupAssembler} wiring
     */
    private static Map<String, Object> buildLoopWireConfigs(
            Map<String, Object> configs, LoopWireScope scope) {
        Map<String, Object> wire = new LinkedHashMap<>(configs);
        if (!wire.containsKey("connections") && !wire.containsKey("loopConnections")) {
            List<Map<String, Object>> bodyEdges =
                    deriveBodyEdges(scope.bodyIdSet(), scope.connections());
            if (!bodyEdges.isEmpty()) {
                wire.put("connections", bodyEdges);
            }
        }
        injectDerivedLoopEndpoints(wire, scope);
        return wire;
    }

    /**
     * Auto-detect loop start/end nodes (Python {@code IRConverter} loop branch): (1) body nodes
     * typed {@code jiuwen.start} / {@code jiuwen.end}, (2) virtual {@code {loopId}_input → body} /
     * {@code body → {loopId}_output} connections, (3) the first/last body fallback applied by
     * {@link StudioLoopGroupAssembler} when neither yields anything.
     *
     * <p>Explicit {@code configs.startNodes} / {@code endNodes} keep precedence (Studio legacy
     * export form) — derived ids are only added when the declaration is absent.
     *
     * @param wire mutable wire configs copy
     * @param scope loop wiring scope (loop id, body ids, IR graph)
     */
    private static void injectDerivedLoopEndpoints(Map<String, Object> wire, LoopWireScope scope) {
        if (!wire.containsKey("startNodes") && !wire.containsKey("start_nodes")) {
            List<String> start = typedBodyNodes(scope.bodyIds(), scope.nodeById(), true);
            appendVirtualTargets(
                    start, scope.bodyIdSet(), scope.connections(), scope.loopId() + "_input", true);
            if (!start.isEmpty()) {
                wire.put("startNodes", start);
            }
        }
        if (!wire.containsKey("endNodes") && !wire.containsKey("end_nodes")) {
            List<String> end = typedBodyNodes(scope.bodyIds(), scope.nodeById(), false);
            appendVirtualTargets(
                    end, scope.bodyIdSet(), scope.connections(), scope.loopId() + "_output", false);
            if (!end.isEmpty()) {
                wire.put("endNodes", end);
            }
        }
    }

    /**
     * Body ids whose IR type is {@code jiuwen.start} (or {@code jiuwen.end}), in {@code loopBody}
     * declaration order.
     *
     * @param bodyIds loop body ids
     * @param nodeById all IR nodes by id
     * @param start true for {@code jiuwen.start}, false for {@code jiuwen.end}
     * @return matching body ids
     */
    private static List<String> typedBodyNodes(
            List<String> bodyIds, Map<String, Map<String, Object>> nodeById, boolean start) {
        List<String> out = new ArrayList<>();
        for (String bid : bodyIds) {
            Map<String, Object> node = nodeById.get(bid);
            if (node == null) {
                continue;
            }
            String type = stringVal(node.get("type")).orElse(null);
            if (start ? IrComponentFactory.isStart(type) : IrComponentFactory.isEnd(type)) {
                out.add(bid);
            }
        }
        return out;
    }

    /**
     * Append loop body ids reachable through the loop's virtual endpoint connections: for
     * {@code start} the targets of {@code {loopId}_input → body}, otherwise the sources of
     * {@code body → {loopId}_output}.
     *
     * @param ids mutable id list (order preserved, no duplicates)
     * @param bodyIdSet loop body ids as a set
     * @param connections top-level IR connections
     * @param endpoint virtual endpoint component id ({@code {loopId}_input} / {@code _output})
     * @param start true when the endpoint feeds the body, false when the body feeds it
     */
    private static void appendVirtualTargets(
            List<String> ids,
            Set<String> bodyIdSet,
            List<Map<String, Object>> connections,
            String endpoint,
            boolean start) {
        for (Map<String, Object> c : connections) {
            Map<String, Object> source = mapOf(c.get("source"));
            Map<String, Object> target = mapOf(c.get("target"));
            Optional<String> src = trimToNonBlank(stringVal(source.get("componentId")).orElse(null));
            Optional<String> tgt = trimToNonBlank(stringVal(target.get("componentId")).orElse(null));
            String body = (start ? tgt : src).orElse(null);
            String virtualId = (start ? src : tgt).orElse(null);
            if (body == null || !endpoint.equals(virtualId) || !bodyIdSet.contains(body)) {
                continue;
            }
            if (!ids.contains(body)) {
                ids.add(body);
            }
        }
    }

    /**
     * Create a loop-body node with the same type dispatch as top-level {@link #createComponent}.
     *
     * @param bodyId body component id
     * @param bodyNode IR node map
     * @param nodeById all IR nodes by id
     * @param connections top-level IR connections
     * @param ctx assemble context
     * @return assembled body component
     */
    private static WorkflowComponent createLoopBodyComponent(
            String bodyId,
            Map<String, Object> bodyNode,
            Map<String, Map<String, Object>> nodeById,
            List<Map<String, Object>> connections,
            IrAssembleContext ctx) {
        String type = stringVal(bodyNode.get("type")).orElse(null);
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = bodyNode.get("configs") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m)
                : new LinkedHashMap<>();
        IrNodeDeclarations decl = IrNodeDeclarations.of(bodyNode);
        decl.injectNameInto(configs);
        IrComponentFactory.injectStreamTransformNodeType(type, configs);
        if (IrComponentFactory.isLoop(type)) {
            FlowLoopNode nested =
                    createLoopComponent(
                            bodyId,
                            configs,
                            new LoopNodeSources(nodeById, connections, decl.outputs()),
                            ctx);
            nested.bindAssembledConfigs(configs);
            nested.refreshAssembledProjection();
            ctx.recordNodeConfig(bodyId, nested.assembledConfigs());
            return nested;
        }
        if (IrComponentFactory.isSubWorkflow(type)) {
            WorkflowComponent sub = createSubWorkflowComponent(bodyId, configs, ctx);
            ctx.recordNodeConfig(bodyId, AbstractStudioNode.projectConfigs(configs));
            return sub;
        }
        return createSimpleLoopBody(bodyId, type, configs, decl, ctx);
    }

    /**
     * Assemble a non-loop, non-subworkflow loop-body node via {@code createSimple}.
     *
     * @param bodyId body component id
     * @param type IR type
     * @param configs node configs
     * @param decl node-level declarations
     * @param ctx assemble context
     * @return assembled simple component
     */
    private static WorkflowComponent createSimpleLoopBody(
            String bodyId,
            String type,
            Map<String, Object> configs,
            IrNodeDeclarations decl,
            IrAssembleContext ctx) {
        WorkflowComponent simple = IrComponentFactory.createSimple(bodyId, type, configs, decl, ctx);
        if (simple instanceof AbstractStudioNode bodyStudio) {
            bodyStudio.refreshAssembledProjection();
            ctx.recordNodeConfig(bodyId, bodyStudio.assembledConfigs());
        } else {
            ctx.recordNodeConfig(bodyId, AbstractStudioNode.projectConfigs(configs));
        }
        return simple;
    }

    /**
     * Collects edges whose both endpoints lie in the loop body.
     *
     * @param bodyIdSet loop body component ids
     * @param connections top-level IR connections
     * @return derived edges in {@code from}/{@code to} form for the loop assembler
     */
    private static List<Map<String, Object>> deriveBodyEdges(
            Set<String> bodyIdSet, List<Map<String, Object>> connections) {
        List<Map<String, Object>> bodyEdges = new ArrayList<>();
        for (Map<String, Object> c : connections) {
            Map<String, Object> source = mapOf(c.get("source"));
            Map<String, Object> target = mapOf(c.get("target"));
            String src = stringVal(source.get("componentId")).orElse(null);
            String tgt = stringVal(target.get("componentId")).orElse(null);
            if (src == null || tgt == null || !bodyIdSet.contains(src) || !bodyIdSet.contains(tgt)) {
                continue;
            }
            Map<String, Object> edge = new LinkedHashMap<>();
            edge.put("from", src);
            edge.put("to", tgt);
            String branchId = stringVal(source.get("branchId")).orElse(null);
            if (branchId != null && !branchId.isBlank()) {
                edge.put("branchId", branchId);
            }
            bodyEdges.add(edge);
        }
        return bodyEdges;
    }

    /**
     * create sub workflow component.
     *
     * @param nodeId String value
     * @param configs Map<String, Object> value
     * @param ctx IrAssembleContext value
     * @return WorkflowComponent result
     */
    private static WorkflowComponent createSubWorkflowComponent(
            String nodeId, Map<String, Object> configs, IrAssembleContext ctx) {
        @SuppressWarnings("unchecked")
        Map<String, Object> reference = configs.get("reference") instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : Map.of();
        String path = stringVal(reference.get("path")).orElse(null);
        String childId = stringVal(reference.get("id")).orElse(null);
        String parentWfId = ctx.workflowId() == null ? "" : ctx.workflowId();
        if (path == null || path.isBlank()) {
            return SkippedSubWorkflowComponent.warnAndCreate(
                    nodeId, "(empty configs.reference.path)", parentWfId);
        }
        Function<String, Map<String, Object>> loader = ctx.childIrLoader();
        if (loader == null) {
            return SkippedSubWorkflowComponent.warnAndCreate(
                    nodeId, path, parentWfId);
        }
        // Lazy: load IR bytes/map now (cheap) but defer graph assembly to first invoke.
        Map<String, Object> childIr = loader.apply(path);
        if (childIr == null || childIr.isEmpty()) {
            // FEAT-031 §4: missing child → WARN + skip unit; do not fail parent assemble.
            return SkippedSubWorkflowComponent.warnAndCreate(nodeId, path, parentWfId);
        }
        // Defensive copy — child build must not mutate caller's map.
        Map<String, Object> irSnapshot = new LinkedHashMap<>(childIr);
        String childWfId = firstNonBlank(
                        stringVal(irSnapshot.get("workflowId")).orElse(null), childId, path)
                .orElse(null);
        // 子流节点输出在 core 侧按 <caller 复合节点 executableId> 作用域落 io_state；
        // child ctx 带上该前缀，IrMemoryAwareInputs 的 transformer 路径才能从 dump 根解析。
        IrAssembleContext childCtx = ctx.childScoped(childWfId, nodeId);
        return new LazySubWorkflowComponent(
                () -> assemble(irSnapshot, childCtx), extractEndUserFieldsOutputs(irSnapshot));
    }

    /**
     * Read the child workflow's End node {@code outputs.userFields} declarations.
     *
     * <p>Used to rebuild the sub-workflow result when core returns null on a resumed completion
     * (child paused on an interaction and finished on the next turn).</p>
     *
     * @param childIr child workflow IR snapshot
     * @return field id → declared ref/schema (empty when the child has no End outputs)
     */
    private static Map<String, Object> extractEndUserFieldsOutputs(Map<String, Object> childIr) {
        Object components = childIr == null ? null : childIr.get("components");
        if (!(components instanceof List<?> list)) {
            return Map.of();
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> comp)
                    || !IrComponentFactory.isEnd(stringVal(comp.get("type")).orElse(null))) {
                continue;
            }
            if (comp.get("outputs") instanceof Map<?, ?> outputs
                    && outputs.get("userFields") instanceof Map<?, ?> uf) {
                Map<String, Object> decl = new LinkedHashMap<>();
                uf.forEach((k, v) -> decl.put(String.valueOf(k), v));
                return decl;
            }
        }
        return Map.of();
    }

    private record WireConnectionsArgs(
            Workflow workflow,
            List<Map<String, Object>> connections,
            Map<String, WorkflowComponent> componentById,
            Set<String> loopBodyIds,
            Map<String, Map<String, Object>> nodeById,
            ParallelJoinPlan parallelPlan,
            IrCrossCuttingConfig crossCutting,
            Map<String, String> laneSentinels) {}

    /**
     * Connection-wiring memo: active lane-dones (Python {@code active_done_nodes}) and deduped
     * source→done pairs.
     */
    private record WireMemo(Set<String> activeDoneNodes, Set<String> wiredPairs) {}

    private record EdgeEnds(String src, String tgt, String branchId) {}

    /**
     * wire connections.
     *
     * @param args WireConnectionsArgs value
     */
    private static void wireConnections(WireConnectionsArgs args) {
        WireMemo memo = new WireMemo(new LinkedHashSet<>(), new HashSet<>());
        Map<String, String> sentinels =
                args.laneSentinels() == null ? Map.of() : args.laneSentinels();
        for (Map<String, Object> c : args.connections()) {
            wireOneConnection(args, c, sentinels, memo);
        }
        // Python IRConverter: filter orphaned _parallel_done then barrier-connect into join.
        wireActiveDoneToJoins(args, memo.activeDoneNodes());
        // Python IRConverter error_branch_groups: @@ edges → {src}_error_branch BranchComponent.
        ErrorBranchWiring.wire(args.workflow(), args.connections(), args.componentById());
        // #406 M26: schema $ref edges Studio omits from connections are re-synthesized here.
        addMissingSchemaRefEdges(args);
    }

    /**
     * wire one connection.
     *
     * @param args WireConnectionsArgs value
     * @param c Map&lt;String, Object&gt; value
     * @param sentinels Map&lt;String, String&gt; value
     * @param memo WireMemo value
     */
    private static void wireOneConnection(
            WireConnectionsArgs args,
            Map<String, Object> c,
            Map<String, String> sentinels,
            WireMemo memo) {
        Map<String, Object> source = mapOf(c.get("source"));
        Map<String, Object> target = mapOf(c.get("target"));
        EdgeEnds ends =
                new EdgeEnds(
                        stringVal(source.get("componentId")).orElse(null),
                        stringVal(target.get("componentId")).orElse(null),
                        stringVal(source.get("branchId")).orElse(null));
        if (ends.src() == null || ends.tgt() == null) {
            // L1#27 / oracle ir_converter: if not source or not target: continue
            return;
        }
        if (args.loopBodyIds().contains(ends.src()) && args.loopBodyIds().contains(ends.tgt())) {
            return;
        }
        if (ends.branchId() != null && !ends.branchId().isBlank()) {
            // Python phase-1 skips @@; deferred to ErrorBranchWiring after the loop.
            if (ends.branchId().contains("@@")) {
                return;
            }
            wireBranchConnection(args, ends, memo);
            return;
        }
        String done = args.parallelPlan().rewriteTarget(ends.src(), ends.tgt(), null).orElse(null);
        if (done != null) {
            wireParallelDoneConnection(args, ends, done, sentinels, memo);
            return;
        }
        // Fan-in marked with parallelBranchId but not owned by the selected fork's lanes.
        // A static edge would join the waitForAll AND set; if that source does not run, the
        // code node never starts (field: three _parallel_done succeed, bare join has no batch-in).
        if (isParallelFanIn(target) && args.parallelPlan().joinTargets().contains(ends.tgt())) {
            return;
        }
        wireDirectConnection(args, ends);
    }

    private static boolean isParallelFanIn(Map<String, Object> target) {
        return stringVal(target.get("parallelBranchId")).filter(id -> !id.isBlank()).isPresent();
    }

    private static void wireBranchConnection(WireConnectionsArgs args, EdgeEnds ends, WireMemo memo) {
        // Branch→done is COMMAND routing (registerConditionalRoutes). done→join is deferred to
        // wireActiveDoneToJoins so orphaned lane-dones stay out of the waitForAll barrier.
        String done =
                args.parallelPlan()
                        .rewriteTarget(ends.src(), ends.tgt(), ends.branchId())
                        .orElse(null);
        if (done != null) {
            memo.activeDoneNodes().add(done);
        }
    }

    private static void wireParallelDoneConnection(
            WireConnectionsArgs args,
            EdgeEnds ends,
            String done,
            Map<String, String> sentinels,
            WireMemo memo) {
        memo.activeDoneNodes().add(done);
        Workflow workflow = args.workflow();
        Map<String, WorkflowComponent> componentById = args.componentById();
        if (sentinels.containsKey(ends.src())) {
            wireViaSentinel(args, ends.src(), done, sentinels, memo);
            return;
        }
        if (!componentById.containsKey(ends.src()) || !componentById.containsKey(done)) {
            return;
        }
        if (!memo.wiredPairs().add(ends.src() + "->" + done)) {
            return;
        }
        if (isStreamEdge(ends.src(), ends.tgt(), args.nodeById(), args.crossCutting())) {
            workflow.addStreamConnection(ends.src(), done);
        } else {
            workflow.addConnection(ends.src(), done);
        }
    }

    /**
     * Barrier-connect active lane-dones into each parallel join (Python {@code active_done_nodes}
     * filter + {@code add_connection(lane_done_nodes, join_target)}).
     *
     * @param args wire args
     * @param activeDone lane-done ids that received a rewrite during edge walk
     */
    private static void wireActiveDoneToJoins(WireConnectionsArgs args, Set<String> activeDone) {
        if (activeDone == null || activeDone.isEmpty()) {
            return;
        }
        for (ParallelJoinPlan.JoinSpec join : args.parallelPlan().joinSpecs()) {
            List<String> laneDones = activeLanesForJoin(join, activeDone, args.componentById());
            if (!laneDones.isEmpty()) {
                connectLaneDonesToJoin(args, join.joinTarget(), laneDones);
            }
        }
    }

    private static List<String> activeLanesForJoin(
            ParallelJoinPlan.JoinSpec join,
            Set<String> activeDone,
            Map<String, WorkflowComponent> componentById) {
        List<String> out = new ArrayList<>();
        if (!componentById.containsKey(join.joinTarget())) {
            return out;
        }
        for (ParallelJoinPlan.Lane lane : join.lanes()) {
            String done = lane.doneNode();
            if (activeDone.contains(done) && componentById.containsKey(done)) {
                out.add(done);
            }
        }
        return out;
    }

    /**
     * Batch-barrier connect active lane-dones into the join (Java golden / prior assembler:
     * {@code done→join} stays on batch edges; stream only feeds into TRANSFORM lane-dones).
     *
     * @param args wire args
     * @param joinTarget parallel join component id
     * @param laneDones active {@code _parallel_done__*} ids
     */
    private static void connectLaneDonesToJoin(
            WireConnectionsArgs args, String joinTarget, List<String> laneDones) {
        if (laneDones.size() == 1) {
            args.workflow().addConnection(laneDones.get(0), joinTarget);
        } else {
            args.workflow().addConnection(laneDones, joinTarget);
        }
    }

    private static void wireViaSentinel(
            WireConnectionsArgs args,
            String src,
            String done,
            Map<String, String> sentinels,
            WireMemo memo) {
        Workflow workflow = args.workflow();
        Map<String, WorkflowComponent> componentById = args.componentById();
        String sentinelId = sentinels.get(src);
        if (componentById.containsKey(src)
                && componentById.containsKey(sentinelId)
                && memo.wiredPairs().add(src + "->" + sentinelId)) {
            workflow.addConnection(src, sentinelId);
        }
        if (componentById.containsKey(sentinelId)
                && componentById.containsKey(done)
                && memo.wiredPairs().add(sentinelId + "->" + done)) {
            workflow.addStreamConnection(sentinelId, done);
        }
    }

    private static void wireDirectConnection(WireConnectionsArgs args, EdgeEnds ends) {
        Map<String, WorkflowComponent> componentById = args.componentById();
        if (!componentById.containsKey(ends.src()) || !componentById.containsKey(ends.tgt())) {
            // L1#27 / oracle: unknown endpoint edges ignored (utils.Json2BpmnXmlParser continue).
            return;
        }
        if (isStreamEdge(ends.src(), ends.tgt(), args.nodeById(), args.crossCutting())) {
            args.workflow().addStreamConnection(ends.src(), ends.tgt());
        } else {
            args.workflow().addConnection(ends.src(), ends.tgt());
        }
    }

    /**
     * Python IRConverter "Add missing connections based on schema references" (#406 M26): for
     * every explicit connection target, scan the target's node-level {@code inputs} declaration
     * for {@code ${src...}} references and wire sources that have no declared edge into the
     * target — a canvas that only drew one incoming edge still hides a data dependency
     * referenced by the target's template.
     *
     * <p>Parity rules (oracle {@code ir_converter.py} "Add missing connections" block):
     * completion is append-only (declared connections are never modified); branch connections
     * ({@code branchId}) do not count as existing pairs; aggregate targets are excluded
     * ({@code _AGGREGATE_TYPES} — aggregate resolves {@code $ref} fields from io_state and extra
     * batch triggers would bypass that path); a stream-source ref completes as a stream edge;
     * a non-stream ref completes as a batch edge only for mix-mode targets (schema also
     * references a stream source) of a stream-input-capable type ({@code Message/End/Card/...}
     * — the oracle explicitly refuses batch edges to pure-batch targets like Code). The stream
     * determination reuses {@code isStreamEdge}, whose #406 M8 target gate matches the oracle:
     * a stream ref completes as a stream edge only into a stream-input-capable non-aggregate
     * target (oracle {@code ir_converter.py:2040-2043}).
     *
     * @param args WireConnectionsArgs value
     */
    private static void addMissingSchemaRefEdges(WireConnectionsArgs args) {
        Set<String> targetIds = new LinkedHashSet<>();
        Set<String> declaredPairs = new HashSet<>();
        collectWireTargetsAndDeclaredPairs(args, targetIds, declaredPairs);
        for (String targetId : targetIds) {
            completeSchemaRefEdgesForTarget(args, targetId, declaredPairs);
        }
    }

    /**
     * Python {@code all_target_ids} / {@code existing_connections}: explicit non-branch targets
     * and their {@code src->tgt} pairs. Loop-body / synthetic endpoints are filtered out later
     * by the componentById membership gates.
     *
     * @param args wire arguments
     * @param targetIds explicit non-branch targets (filled in)
     * @param declaredPairs declared {@code src->tgt} pairs (filled in)
     */
    private static void collectWireTargetsAndDeclaredPairs(
            WireConnectionsArgs args, Set<String> targetIds, Set<String> declaredPairs) {
        for (Map<String, Object> c : args.connections()) {
            Map<String, Object> source = mapOf(c.get("source"));
            Map<String, Object> target = mapOf(c.get("target"));
            Optional<String> src = trimToNonBlank(stringVal(source.get("componentId")).orElse(null));
            Optional<String> tgt = trimToNonBlank(stringVal(target.get("componentId")).orElse(null));
            boolean hasBranchId =
                    trimToNonBlank(stringVal(source.get("branchId")).orElse(null)).isPresent();
            if (src.isEmpty() || tgt.isEmpty() || hasBranchId) {
                continue;
            }
            targetIds.add(tgt.get());
            declaredPairs.add(src.get() + "->" + tgt.get());
        }
    }

    /**
     * Complete the missing {@code ${ref}} edges of one target (Python "Add missing connections
     * based on schema references"). A stream ref completes as a stream edge only into a
     * stream-input-capable non-aggregate target (oracle {@code ir_converter.py:2040-2043}).
     *
     * @param args wire arguments
     * @param targetId explicit target id
     * @param declaredPairs declared {@code src->tgt} pairs (updated with completed edges)
     */
    private static void completeSchemaRefEdgesForTarget(
            WireConnectionsArgs args, String targetId, Set<String> declaredPairs) {
        Map<String, Object> targetNode = args.nodeById().get(targetId);
        if (targetNode == null || !args.componentById().containsKey(targetId)) {
            return;
        }
        String targetType = stringVal(targetNode.get("type")).orElse(null);
        if (isAggregateType(targetType)) {
            return;
        }
        Set<String> refSourceIds =
                extractSchemaRefSourceIds(
                        IrNodeDeclarations.of(targetNode).inputs(), args.componentById());
        // Python has_stream_ref (ir_converter.py:2030-2032): the target participates in
        // mix mode when its schema references any stream source — only then do non-stream
        // refs complete as batch edges (elif gate ir_converter.py:2047-2053). Computed via
        // isStreamEdge, whose target gate is no-op here: aggregates were skipped above and
        // non-capable targets cannot complete any edge, so for the reachable targets this
        // is exactly the oracle's pure stream-source membership.
        boolean hasStreamRef = false;
        for (String refSourceId : refSourceIds) {
            if (isStreamEdge(refSourceId, targetId, args.nodeById(), args.crossCutting())) {
                hasStreamRef = true;
                break;
            }
        }
        boolean streamCapableTarget = isStreamInputCapableTarget(targetType);
        for (String sourceId : refSourceIds) {
            if (sourceId.equals(targetId) || !args.componentById().containsKey(sourceId)) {
                continue;
            }
            if (!declaredPairs.add(sourceId + "->" + targetId)) {
                continue;
            }
            if (isStreamEdge(sourceId, targetId, args.nodeById(), args.crossCutting())) {
                args.workflow().addStreamConnection(sourceId, targetId);
            } else if (hasStreamRef && streamCapableTarget) {
                args.workflow().addConnection(sourceId, targetId);
            } else {
                String.valueOf(Boolean.FALSE);
            }
        }
    }

    /**
     * Python {@code _extract_source_component_ids}: component ids referenced by {@code ${path}}
     * refs in a node-level inputs declaration. Special roots (query/sys/...) and ids that are
     * not registered components are skipped.
     *
     * @param inputsDeclaration node-level inputs value (nullable)
     * @param componentById registered components
     * @return referenced source component ids (insertion-ordered)
     */
    private static Set<String> extractSchemaRefSourceIds(
            Object inputsDeclaration, Map<String, WorkflowComponent> componentById) {
        Set<String> out = new LinkedHashSet<>();
        collectSchemaRefSourceIds(inputsDeclaration, componentById, out);
        return out;
    }

    /**
     * Walk a schema value for reference tokens (Python {@code _iter_reference_paths} on a
     * {@code _convert_schema} result: {@code ${path}} tokens, bare {@code {path}} tokens, and
     * {@code sourceType: reference} string values normalized to refs).
     *
     * @param value schema value (map / list / string / other)
     * @param componentById registered components
     * @param out collected source component ids
     */
    private static void collectSchemaRefSourceIds(
            Object value, Map<String, WorkflowComponent> componentById, Set<String> out) {
        if (value instanceof Map<?, ?> m) {
            Object sourceType = m.get("sourceType");
            if (m.get("value") instanceof String refValue
                    && "reference".equalsIgnoreCase(stringVal(sourceType).orElse(""))
                    && !refValue.contains("${")) {
                recordSchemaRefTokens("${" + refValue + "}", componentById, out);
            }
            for (Object v : m.values()) {
                collectSchemaRefSourceIds(v, componentById, out);
            }
            return;
        }
        if (value instanceof List<?> list) {
            for (Object item : list) {
                collectSchemaRefSourceIds(item, componentById, out);
            }
            return;
        }
        if (value instanceof String s) {
            recordSchemaRefTokens(s, componentById, out);
        }
    }

    /**
     * Extract reference source ids from one schema string.
     *
     * @param text schema string (may embed several tokens)
     * @param componentById registered components
     * @param out collected source component ids
     */
    private static void recordSchemaRefTokens(
            String text, Map<String, WorkflowComponent> componentById, Set<String> out) {
        Matcher open = SCHEMA_REF_TOKEN.matcher(text);
        while (open.find()) {
            recordSchemaRefSource(open.group(1), componentById, out);
        }
        Matcher bare = BARE_SCHEMA_REF_TOKEN.matcher(text);
        while (bare.find()) {
            recordSchemaRefSource(bare.group(1), componentById, out);
        }
    }

    /**
     * Record the source component id of one reference path (Python
     * {@code ref_path.split(".", 1)[0]}).
     *
     * @param refPath inner reference path (without {@code ${}})
     * @param componentById registered components
     * @param out collected source component ids
     */
    private static void recordSchemaRefSource(
            String refPath, Map<String, WorkflowComponent> componentById, Set<String> out) {
        String sourceId = refPath.trim();
        int dot = sourceId.indexOf('.');
        if (dot >= 0) {
            sourceId = sourceId.substring(0, dot);
        }
        sourceId = sourceId.trim();
        if (sourceId.isEmpty() || SPECIAL_REF_ROOTS.contains(sourceId)) {
            return;
        }
        if (componentById.containsKey(sourceId)) {
            out.add(sourceId);
        }
    }

    /**
     * collect stream source ids.
     *
     * <p>Oracle {@code ir_stream_source_ids} ({@code ir_converter.py:1664-1680}): the exact
     * LLM family with {@code configs.stream}, else a streaming API type with {@code
     * configs.streaming}. {@code jiuwen.agent}/{@code jiuwen.flowAgent} ARE stream sources;
     * {@code streamTransform} and {@code LLMReAct} are not.
     *
     * @param components List<Map<String, Object>> value
     * @return Set<String> result
     */
    private static Set<String> collectStreamSourceIds(List<Map<String, Object>> components) {
        Set<String> out = new LinkedHashSet<>();
        for (Map<String, Object> node : components) {
            String id = stringVal(node.get("id")).orElse(null);
            String type = stringVal(node.get("type")).orElse(null);
            if (id == null || type == null) {
                continue;
            }
            String nt = IrComponentFactory.normalizeType(type);
            Map<String, Object> configs = mapOf(node.get("configs"));
            // Python IRConverter: LLM types use configs.stream; _STREAMING_API_TYPES use streaming.
            if (isLlmStreamSourceType(nt) && truthy(configs.get("stream"))) {
                out.add(id);
            } else if (isStreamingApiType(nt) && truthy(configs.get("streaming"))) {
                out.add(id);
            } else {
                String.valueOf(Boolean.FALSE);
            }
        }
        return out;
    }

    /**
     * LLM stream-source types (Python {@code _llm_types} for {@code configs.stream}).
     *
     * <p>Oracle {@code ir_stream_source_ids} LLM family ({@code ir_converter.py:1665-1670}): the
     * exact set {@code jiuwen.llm / jiuwen.llm_chain / jiuwen.llmChain / jiuwen.LLMComponent}
     * (lowercased here by {@code normalizeType}). {@code jiuwen.LLMReAct} is deliberately absent —
     * the oracle keeps the raw type for stream-source membership even though the component
     * converts to FlowAgent.
     *
     * @param normalizedType normalized IR type
     * @return true when LLM chain family
     */
    private static boolean isLlmStreamSourceType(String normalizedType) {
        return "jiuwen.llm".equals(normalizedType)
                || "jiuwen.llm_chain".equals(normalizedType)
                || "jiuwen.llmchain".equals(normalizedType)
                || "jiuwen.llmcomponent".equals(normalizedType);
    }

    /**
     * Streaming API / Agent types (Python {@code _STREAMING_API_TYPES} + {@code configs.streaming}).
     *
     * @param normalizedType normalized IR type
     * @return true when plugin/api/agent family
     */
    private static boolean isStreamingApiType(String normalizedType) {
        return "jiuwen.plugin".equals(normalizedType)
                || "jiuwen.api".equals(normalizedType)
                || "jiuwen.flowapi".equals(normalizedType)
                || "jiuwen.agent".equals(normalizedType)
                || "jiuwen.flowagent".equals(normalizedType);
    }

    /**
     * Python {@code parallel_stream_done_inputs}: lane-done nodes that should be TRANSFORM with a
     * stream schema referencing the streaming terminal.
     *
     * @param connections IR connections
     * @param nodeById component id → IR node
     * @param parallelPlan parallel join plan
     * @param streamSourceIds ids that emit streams
     * @return done-node id → stream input schema
     */
    private static Map<String, Map<String, Object>> collectParallelStreamDoneInputs(
            List<Map<String, Object>> connections,
            Map<String, Map<String, Object>> nodeById,
            ParallelJoinPlan parallelPlan,
            Set<String> streamSourceIds) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> c : connections) {
            Map<String, Object> source = mapOf(c.get("source"));
            Map<String, Object> target = mapOf(c.get("target"));
            String src = stringVal(source.get("componentId")).orElse(null);
            String tgt = stringVal(target.get("componentId")).orElse(null);
            String branchId = stringVal(source.get("branchId")).orElse(null);
            if (src == null || tgt == null || (branchId != null && !branchId.isBlank())) {
                continue;
            }
            String done = parallelPlan.rewriteTarget(src, tgt, null).orElse(null);
            if (done == null || !streamSourceIds.contains(src)) {
                continue;
            }
            Map<String, Object> tgtNode = nodeById.get(tgt);
            String tgtType =
                    tgtNode == null ? null : stringVal(tgtNode.get("type")).orElse(null);
            if (!isStreamInputCapableTarget(tgtType) || isAggregateType(tgtType)) {
                continue;
            }
            out.put(done, Map.of("userFields", Map.of("stream", "${" + src + "}")));
        }
        return out;
    }

    /**
     * Returns whether stream input capable target.
     *
     * <p>Oracle {@code _STREAM_INPUT_CAPABLE_TARGET_TYPES} ({@code ir_converter.py:2932-2943}):
     * end / flowAgent / message / card / streamTransform plus the aggregate family.
     *
     * @param type String value
     * @return boolean result
     */
    private static boolean isStreamInputCapableTarget(String type) {
        if (type == null) {
            return false;
        }
        String nt = IrComponentFactory.normalizeType(type);
        return "jiuwen.end".equals(nt)
                || "jiuwen.flowagent".equals(nt)
                || "jiuwen.message".equals(nt)
                || "jiuwen.card".equals(nt)
                || "jiuwen.streamtransform".equals(nt)
                || "jiuwen.aggregate".equals(nt)
                || "jiuwen.flowaggregate".equals(nt)
                || "jiuwen.aggregation".equals(nt);
    }

    /**
     * Returns whether aggregate type.
     *
     * @param type String value
     * @return boolean result
     */
    private static boolean isAggregateType(String type) {
        if (type == null) {
            return false;
        }
        String nt = IrComponentFactory.normalizeType(type);
        return "jiuwen.aggregate".equals(nt)
                || "jiuwen.flowaggregate".equals(nt)
                || "jiuwen.aggregation".equals(nt);
    }

    /**
     * truthy.
     *
     * @param v Object value
     * @return boolean result
     */
    private static boolean truthy(Object v) {
        return Boolean.TRUE.equals(v) || "true".equalsIgnoreCase(String.valueOf(v));
    }

    /**
     * Returns whether stream edge — oracle {@code IRConverter._is_stream_connection}
     * ({@code ir_converter.py:2972-3006}).
     *
     * <p>Target gate (#406 M8): aggregate targets are always batch — a stream edge would
     * trigger COLLECT and skip the io_state read path aggregate resolves {@code $ref} fields
     * through (oracle comment at {@code ir_converter.py:2988-2992}); otherwise the target must
     * be stream-input-capable ({@code _STREAM_INPUT_CAPABLE_TARGET_TYPES}, {@link
     * #isStreamInputCapableTarget}). The oracle's explicit {@code end + isStreamOut} special
     * case is subsumed here: end is capable, so any stream source into end streams regardless
     * of {@code isStreamOut}.
     *
     * <p>Source gate: the source must be a stream source per oracle {@code
     * ir_stream_source_ids} — LLM family or streaming API type ({@code agent}/{@code
     * flowAgent} included, {@code streamTransform}/{@code LLMReAct} excluded). The
     * stream-enabled determination keeps the node-level cross-cutting override and the
     * {@code stream/streaming/isStreamOut/is_stream_out} chain: {@code IrCrossCuttingAssembler}
     * derives node entries from the same configs keys with the same priority, so on
     * IR-assembled data this matches the oracle's per-family key check ({@code stream} for
     * LLM, {@code streaming} for API) and only widens it for key combinations no real IR
     * shape produces.
     *
     * @param src String value
     * @param tgt String value
     * @param nodeById Map<String, Map<String, Object>> value
     * @param crossCutting IrCrossCuttingConfig value
     * @return boolean result
     */
    private static boolean isStreamEdge(
            String src,
            String tgt,
            Map<String, Map<String, Object>> nodeById,
            IrCrossCuttingConfig crossCutting) {
        Map<String, Object> tgtNode = nodeById.get(tgt);
        String targetType = tgtNode == null ? null : stringVal(tgtNode.get("type")).orElse(null);
        if (isAggregateType(targetType)) {
            return false;
        }
        if (!isStreamInputCapableTarget(targetType)) {
            return false;
        }
        Map<String, Object> srcNode = nodeById.get(src);
        if (srcNode == null) {
            return false;
        }
        String type = stringVal(srcNode.get("type")).orElse(null);
        if (type == null) {
            return false;
        }
        String nt = IrComponentFactory.normalizeType(type);
        // #406 M8 / oracle ir_stream_source_ids: only LLM stream and _STREAMING_API_TYPES are
        // stream-edge sources — streamTransform consumes streams but is not a source (ir_converter
        // never adds it to ir_stream_source_ids, and _is_stream_connection requires membership).
        if (!isLlmStreamSourceType(nt) && !isStreamingApiType(nt)) {
            return false;
        }
        // Node-level flag from cross-cutting object (do not inherit workflow-level stream here —
        // that drives end responseMode / host Tracer preference, not every edge).
        if (crossCutting != null) {
            IrCrossCuttingConfig.NodeCrossCutting n = crossCutting.node(src);
            if (n != null && n.streamEnabled() != null) {
                return n.streamEnabled();
            }
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = srcNode.get("configs") instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : Map.of();
        Object stream = configs.get("stream");
        if (stream == null) {
            stream = configs.get("streaming");
        }
        if (stream == null) {
            stream = configs.get("isStreamOut");
        }
        if (stream == null) {
            stream = configs.get("is_stream_out");
        }
        return Boolean.TRUE.equals(stream) || "true".equalsIgnoreCase(String.valueOf(stream));
    }

    /**
     * collect loop body ids.
     *
     * @param components List<Map<String, Object>> value
     * @param nodeById Map<String, Map<String, Object>> value
     * @return Set<String> result
     */
    private static Set<String> collectLoopBodyIds(
            List<Map<String, Object>> components, Map<String, Map<String, Object>> nodeById) {
        Set<String> ids = new HashSet<>();
        for (Map<String, Object> n : components) {
            if (!IrComponentFactory.isLoop(stringVal(n.get("type")).orElse(null))) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> configs = n.get("configs") instanceof Map<?, ?> m
                    ? (Map<String, Object>) m
                    : Map.of();
            for (String bid : stringList(configs.get("loopBody"))) {
                if (nodeById.containsKey(bid)) {
                    ids.add(bid);
                }
            }
            for (String bid : stringList(configs.get("loop_body"))) {
                if (nodeById.containsKey(bid)) {
                    ids.add(bid);
                }
            }
        }
        return ids;
    }

    /**
     * Convert IR inputs/outputs map to a core IO schema.
     *
     * <p>Absent or empty → empty Optional (caller uses {@code orElse(null)} to skip {@code
     * getBySchema} filtering in {@code Vertex.postInvoke}). An empty {@code Map} is not equivalent
     * to null: core treats non-null empty schema as "project to zero keys" and stores {@code {}}.
     *
     * @param raw IR inputs/outputs value
     * @return schema map when present and non-empty
     */
    @SuppressWarnings("unchecked")
    private static Optional<Map<String, Object>> convertSchema(Object raw) {
        Object converted = convertSchemaValue(raw);
        if (!(converted instanceof Map<?, ?> m) || m.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new LinkedHashMap<>((Map<String, Object>) m));
    }

    /**
     * Python {@code IRConverter._convert_schema} parity: recurse into dict/list values, then
     * try {@link #compactNamedInputItems} on every list.
     *
     * @param value raw schema value
     * @return converted value (list stays a list when compaction does not apply)
     */
    private static Object convertSchemaValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> converted = new LinkedHashMap<>();
            map.forEach((k, v) -> converted.put(String.valueOf(k), convertSchemaValue(v)));
            return converted;
        }
        if (value instanceof List<?> list) {
            List<Object> converted = new ArrayList<>(list.size());
            for (Object item : list) {
                converted.add(convertSchemaValue(item));
            }
            Optional<Map<String, Object>> compacted = compactNamedInputItems(converted);
            if (compacted.isPresent()) {
                return compacted.get();
            }
            return converted;
        }
        return value;
    }

    /**
     * Python {@code _compact_named_input_items} parity: a non-empty all-dict list whose items
     * carry a name ({@code name} / {@code id} / {@code fieldName}) plus {@code value} or
     * {@code default} compacts to {@code {name: value}}; anything else yields empty (keep list).
     *
     * @param items converted list items
     * @return compacted dict, empty when the list is not a field-declaration list
     */
    private static Optional<Map<String, Object>> compactNamedInputItems(List<?> items) {
        if (items.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> compacted = new LinkedHashMap<>();
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> field)) {
                return Optional.empty();
            }
            Optional<Object> name = fieldNameOf(field);
            if (name.isEmpty()) {
                return Optional.empty();
            }
            if (field.containsKey("value")) {
                compacted.put(String.valueOf(name.get()), field.get("value"));
            } else if (field.containsKey("default")) {
                compacted.put(String.valueOf(name.get()), field.get("default"));
            } else {
                return Optional.empty();
            }
        }
        return Optional.of(compacted);
    }

    private static Optional<Object> fieldNameOf(Map<?, ?> field) {
        for (String key : List.of("name", "id", "fieldName")) {
            Object candidate = field.get(key);
            if (candidate != null && !String.valueOf(candidate).isEmpty()) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    /**
     * Build Core start {@code inputs_schema} aligned with Python
     * {@code IRConverter._build_start_inputs_schema}.
     *
     * @param node IR start component map (may be null)
     * @return schema with {@code query}/{@code sys}/{@code global_variables} and extra userFields
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> buildStartInputsSchema(Map<String, Object> node) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("query", "${query}");
        schema.put("sys", "${sys}");
        schema.put("global_variables", "${global_variables}");
        if (node == null) {
            return schema;
        }
        Object configsObj = node.get("configs");
        if (!(configsObj instanceof Map<?, ?> configs)) {
            return schema;
        }
        Object userFieldsObj = configs.get("userFields");
        if (!(userFieldsObj instanceof Map<?, ?> userFields)) {
            return schema;
        }
        Object inputsObj = userFields.get("inputs");
        if (!(inputsObj instanceof List<?> inputs)) {
            return schema;
        }
        for (Object item : inputs) {
            if (!(item instanceof Map<?, ?> field)) {
                continue;
            }
            Object fieldId = field.get("id");
            if (fieldId == null) {
                continue;
            }
            String root = String.valueOf(fieldId).trim();
            if (root.isEmpty()
                    || "query".equals(root)
                    || "sys".equals(root)
                    || "global_variables".equals(root)) {
                continue;
            }
            schema.put(root, "${" + root + "}");
        }
        return schema;
    }

    /**
     * normalize list.
     *
     * @param raw Object value
     * @return Object>> result
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> normalizeList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                out.add((Map<String, Object>) m);
            }
        }
        return out;
    }

    /**
     * map of.
     *
     * @param raw Object value
     * @return Object> result
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object raw) {
        if (raw instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        return Map.of();
    }

    /**
     * string list.
     *
     * @param raw Object value
     * @return List<String> result
     */
    private static List<String> stringList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            if (o != null) {
                out.add(String.valueOf(o));
            }
        }
        return out;
    }

    /**
     * string val.
     *
     * @param o Object value
     * @return Optional<String> result
     */
    private static Optional<String> stringVal(Object o) {
        if (o == null) {
            return Optional.empty();
        }
        String s = String.valueOf(o);
        return s.isBlank() ? Optional.empty() : Optional.of(s);
    }

    /**
     * Trimmed value, or {@link Optional#empty()} when absent/blank (Python
     * {@code (... or "").strip()}).
     *
     * @param value raw value (nullable)
     * @return trimmed value or empty
     */
    private static Optional<String> trimToNonBlank(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? Optional.empty() : Optional.of(trimmed);
    }

    /**
     * first non blank.
     *
     * @param vals String... value
     * @return Optional<String> result
     */
    private static Optional<String> firstNonBlank(String... vals) {
        for (String v : vals) {
            if (v != null && !v.isBlank()) {
                return Optional.of(v);
            }
        }
        return Optional.empty();
    }

    /**
     * component registry.
     *
     * @param componentById Map<String, WorkflowComponent> value
     * @param startId String value
     * @param endId String value
     * @return record result
     */
    private record ComponentRegistry(
            Map<String, WorkflowComponent> componentById, String startId, String endId) {}
}

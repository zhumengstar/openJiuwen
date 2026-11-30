/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.adapter.control;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.graph.Graph;
import com.openjiuwen.core.graph.Vertex;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.core.workflow.component.ComponentAbility;
import com.openjiuwen.core.workflow.component.loop.LoopBreakComponent;
import com.openjiuwen.core.workflow.component.loop.LoopGroup;
import com.openjiuwen.core.workflow.components.flow.loop.LoopComponent;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.nodes.FlowBranchNode;
import com.openjiuwen.studio.dsl.util.ConditionEvaluator;
import com.openjiuwen.studio.dsl.util.DeepCopies;
import com.openjiuwen.studio.dsl.util.PathResolver;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Assemble pre-built loop body children into core {@link LoopGroup} + {@link LoopComponent}
 * (same shape as Python {@code test_loop_component.py} / {@code LoopComponent + LoopGroup}).
 *
 * @since 2026-08-26
 */
public final class StudioLoopGroupAssembler {
    private static final String STUDIO_ARR_LOOP_VAR = "arrLoopVar";
    private static final String STUDIO_ARR_LOOP_ITEM_KEY = "arrLoopVar.item";
    private static final String STUDIO_NUM_LOOP_VAR = "numLoopVar";
    private static final String STUDIO_INTERMEDIATE_LOOP_VAR = "intermediateLoopVar";

    /**
     * Studio IR {@code loopType} → core {@code LoopType} value (Python {@code _LOOP_TYPE_MAP}).
     */
    private static final Map<String, String> LOOP_TYPE_MAP =
            Map.of(
                    "numLoop", "number",
                    "arrayLoop", "array",
                    "infiniteLoop", "always_true");

    private StudioLoopGroupAssembler() {}

    /**
     * Pre-built loop body child.
     *
     * @param executable body node executable
     * @param inputsSchema optional inputs schema (empty when absent)
     * @param abilities core abilities to register on the loop group (empty for batch-only nodes)
     */
    public record LoopBodyChild(
            ComponentExecutable executable,
            Map<String, Object> inputsSchema,
            List<ComponentAbility> abilities) {
        public LoopBodyChild {
            Objects.requireNonNull(executable, "executable");
            inputsSchema = inputsSchema == null ? Map.of() : Map.copyOf(inputsSchema);
            abilities = abilities == null ? List.of() : List.copyOf(abilities);
        }

        public LoopBodyChild(ComponentExecutable executable) {
            this(executable, Map.of(), List.of());
        }

        public LoopBodyChild(ComponentExecutable executable, Map<String, Object> inputsSchema) {
            this(executable, inputsSchema, List.of());
        }
    }

    /**
     * assemble.
     *
     * @param loopNodeId loopNodeId
     * @param configs configs
     * @param bodyChildren bodyChildren
     * @param ctx ctx
     * @param frame frame
     * @return result
     */
    public static AssembledLoop assemble(
            String loopNodeId,
            Map<String, Object> configs,
            List<OrderedLoopBodyChild> bodyChildren,
            NodeBuildContext ctx,
            AtomicReference<Map<String, Object>> frame) {
        return assemble(loopNodeId, configs, bodyChildren, new LoopAssemblyInputs(ctx, frame, null));
    }

    /**
     * Build plumbing plus the node-level {@code outputs} declaration for
     * {@link #assemble(String, Map, List, LoopAssemblyInputs)}.
     *
     * @param ctx node build context
     * @param frame workflow variable frame
     * @param declaredOutputs node-level {@code outputs} declaration (nullable)
     */
    public record LoopAssemblyInputs(
            NodeBuildContext ctx,
            AtomicReference<Map<String, Object>> frame,
            Object declaredOutputs) {}

    /**
     * assemble with the node-level {@code outputs} declaration (Python {@code IRConverter}:
     * {@code output_schema = _convert_schema(node.get("outputs"))}).
     *
     * @param loopNodeId loopNodeId
     * @param configs configs
     * @param bodyChildren bodyChildren
     * @param inputs build context, variable frame and node-level {@code outputs} declaration
     * @return result
     */
    public static AssembledLoop assemble(
            String loopNodeId,
            Map<String, Object> configs,
            List<OrderedLoopBodyChild> bodyChildren,
            LoopAssemblyInputs inputs) {
        NodeBuildContext ctx = inputs.ctx();
        AtomicReference<Map<String, Object>> frame = inputs.frame();
        Object declaredOutputs = inputs.declaredOutputs();
        Map<String, Object> conf = configs == null ? Map.of() : configs;
        List<OrderedLoopBodyChild> body = bodyChildren == null ? List.of() : bodyChildren;

        LoopGroup group = new LoopGroup();
        String loopType = mapLoopType(stringVal(conf.getOrDefault("loop_type", conf.get("loopType"))));
        String arrayKey = resolveArrayKey(conf);
        // Python runs a loop body as a sub-workflow per iteration: only loop-state variables
        // survive into the next iteration. core keeps the body in one LoopGroup, so the adapter
        // frame keeps the seed keys and drops everything the body produced when the marker moves.
        AtomicReference<Map<String, Object>> seedRef = new AtomicReference<>();
        AtomicReference<Object> iterationRef = new AtomicReference<>();
        List<String> ids = addBodyComponents(new BodyAssemblyArgs(
                body, group, loopNodeId, loopType, arrayKey, ctx, frame, seedRef, iterationRef));

        String breakNodeId = resolveBreakNode(conf, group, frame);

        wireGraph(group, ids, breakNodeId, conf, body);

        Map<String, Object> outputSchema = toCoreOutputSchema(conf, ids, declaredOutputs);
        LoopComponent loop = new LoopComponent(group, outputSchema);
        boolean declared = declaredOutputs instanceof Map<?, ?> m && !m.isEmpty();
        return new AssembledLoop(loop, outputSchema, ids, breakNodeId, frame, declared, seedRef, iterationRef);
    }

    /**
     * Ordered loop body child (id + executable + optional inputs schema).
     *
     * @param id body node id
     * @param child pre-built executable
     */
    public record OrderedLoopBodyChild(String id, LoopBodyChild child) {
        public OrderedLoopBodyChild {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(child, "child");
        }
    }

    private static List<String> addBodyComponents(BodyAssemblyArgs args) {
        List<OrderedLoopBodyChild> body = args.body();
        LoopGroup group = args.group();
        String loopNodeId = args.loopNodeId();
        String loopType = args.loopType();
        String arrayKey = args.arrayKey();
        NodeBuildContext ctx = args.ctx();
        AtomicReference<Map<String, Object>> frame = args.frame();
        AtomicReference<Map<String, Object>> seedRef = args.seedRef();
        AtomicReference<Object> iterationRef = args.iterationRef();
        List<String> ids = new ArrayList<>();
        for (OrderedLoopBodyChild entry : body) {
            ids.add(entry.id());
            Map<String, Object> inputsSchema = entry.child().inputsSchema();
            if (inputsSchema == null || inputsSchema.isEmpty()) {
                Map<String, Object> schema = new LinkedHashMap<>();
                schema.put("index", "${" + loopNodeId + ".index}");
                if ("array".equalsIgnoreCase(loopType) && arrayKey != null) {
                    schema.put(arrayKey, "${" + loopNodeId + "." + arrayKey + "}");
                }
                inputsSchema = schema;
            }
            StudioLoopBodyAdapter adapter =
                    new StudioLoopBodyAdapter(entry.child().executable(), ctx, frame, loopNodeId,
                            entry.id(), inputsSchema, seedRef, iterationRef);
            List<ComponentAbility> abilities = entry.child().abilities();
            if (abilities.isEmpty()) {
                group.addWorkflowComp(entry.id(), adapter, inputsSchema);
            } else {
                // Python IRConverter._add_component: stream body nodes register STREAM only, so
                // the loop group calls stream() instead of invoke() (mock fingerprint parity).
                group.addWorkflowComp(entry.id(), adapter, null, inputsSchema, null, null, null, abilities);
            }
        }
        return ids;
    }

    private record BodyAssemblyArgs(
            List<OrderedLoopBodyChild> body,
            LoopGroup group,
            String loopNodeId,
            String loopType,
            String arrayKey,
            NodeBuildContext ctx,
            AtomicReference<Map<String, Object>> frame,
            AtomicReference<Map<String, Object>> seedRef,
            AtomicReference<Object> iterationRef) {}

    private static String resolveBreakNode(
            Map<String, Object> configs, LoopGroup group, AtomicReference<Map<String, Object>> frame) {
        Object breakCond = configs.get("breakCondition");
        if (breakCond == null) {
            breakCond = configs.get("break_condition");
        }
        if (breakCond != null) {
            group.addWorkflowComp("_studio_break", new StudioLoopBreakAdapter(breakCond, frame));
            return "_studio_break";
        }
        return "";
    }

    private static void wireGraph(
            LoopGroup group,
            List<String> ids,
            String breakNodeId,
            Map<String, Object> configs,
            List<OrderedLoopBodyChild> body) {
        List<String> start = stringList(configs.getOrDefault("startNodes", configs.get("start_nodes")));
        List<String> end = stringList(configs.getOrDefault("endNodes", configs.get("end_nodes")));
        List<Conn> conns = parseConnections(configs.getOrDefault("connections", configs.get("loopConnections")));

        if (start.isEmpty() && !ids.isEmpty()) {
            start = List.of(ids.get(0));
        }
        if (conns.isEmpty() && ids.size() > 1) {
            for (int i = 0; i < ids.size() - 1; i++) {
                conns.add(new Conn(ids.get(i), ids.get(i + 1), null));
            }
        }
        linkBreakConnections(conns, ids, end, breakNodeId);
        List<String> effectiveEnd = effectiveEndNodes(ids, end, breakNodeId);
        if (!start.isEmpty()) {
            group.startNodes(start);
        }
        if (!effectiveEnd.isEmpty()) {
            group.endNodes(effectiveEnd);
        }
        wireConnections(group, conns, body);
    }

    /**
     * Link the declared iteration-end nodes (or the last body node) to the break adapter.
     *
     * @param conns loop body connections
     * @param ids loop body ids in declaration order
     * @param end declared end node ids
     * @param breakNodeId break adapter id ({@code ""} when absent)
     */
    private static void linkBreakConnections(
            List<Conn> conns, List<String> ids, List<String> end, String breakNodeId) {
        if (breakNodeId == null || breakNodeId.isBlank()) {
            return;
        }
        // A declared break condition is evaluated at the end of EVERY iteration. The derived
        // iteration-end nodes (IR `{loop}_output` sources) may be several nodes (e.g. a
        // classification lane and a QA lane); linking only the last declared body id misses the
        // lane that actually ends the round, so the loop never breaks (dryrun case2).
        if (!end.isEmpty()) {
            addBreakEndConnections(conns, end, breakNodeId);
            return;
        }
        if (!ids.isEmpty()) {
            conns.add(new Conn(ids.get(ids.size() - 1), breakNodeId, null));
        }
    }

    private static void addBreakEndConnections(
            List<Conn> conns, List<String> end, String breakNodeId) {
        for (String endId : end) {
            if (!breakNodeId.equals(endId)) {
                conns.add(new Conn(endId, breakNodeId, null));
            }
        }
    }

    /**
     * Effective loop end nodes: the break adapter when declared, else declared ends, else last body id.
     *
     * @param ids loop body ids in declaration order
     * @param end declared end node ids
     * @param breakNodeId break adapter id ({@code ""} when absent)
     * @return effective end node ids
     */
    private static List<String> effectiveEndNodes(List<String> ids, List<String> end, String breakNodeId) {
        List<String> effectiveEnd = new ArrayList<>();
        if (breakNodeId != null && !breakNodeId.isBlank()) {
            effectiveEnd.add(breakNodeId);
            return effectiveEnd;
        }
        if (!end.isEmpty()) {
            effectiveEnd.addAll(end);
            return effectiveEnd;
        }
        if (!ids.isEmpty()) {
            effectiveEnd.add(ids.get(ids.size() - 1));
        }
        return effectiveEnd;
    }

    private static void wireConnections(
            LoopGroup group, List<Conn> conns, List<OrderedLoopBodyChild> body) {
        // Branch body nodes must use conditional edges (Python BranchComponent router):
        // ordinary edges would fan out every branch target and run e.g. the QA default lane
        // alongside the LLM lane. Collect targets per (branch node, branchId) first.
        Map<BranchRoute, List<String>> branchTargets = new LinkedHashMap<>();
        Map<String, FlowBranchNode> branchNodes = new LinkedHashMap<>();
        for (Conn c : conns) {
            Optional<FlowBranchNode> branch = branchNodeOf(body, c.from());
            if (branch.isPresent() && c.branchId() != null && !c.branchId().isBlank()) {
                branchNodes.put(c.from(), branch.get());
                branchTargets.computeIfAbsent(
                        new BranchRoute(c.from(), c.branchId()), k -> new ArrayList<>())
                        .add(c.to());
                continue;
            }
            group.addConnection(c.from, c.to);
        }
        for (Map.Entry<BranchRoute, List<String>> entry : branchTargets.entrySet()) {
            FlowBranchNode branch = branchNodes.get(entry.getKey().nodeId());
            if (branch != null) {
                branch.registerRoute(entry.getKey().branchId(), entry.getValue());
            }
        }
    }

    /**
     * Resolve the underlying {@link FlowBranchNode} for a loop body id.
     *
     * @param body loop body children
     * @param id body node id
     * @return branch node, or empty for non-branch nodes
     */
    private static Optional<FlowBranchNode> branchNodeOf(List<OrderedLoopBodyChild> body, String id) {
        if (body == null) {
            return Optional.empty();
        }
        for (OrderedLoopBodyChild entry : body) {
            if (entry.id().equals(id) && entry.child().executable() instanceof FlowBranchNode branch) {
                return Optional.of(branch);
            }
        }
        return Optional.empty();
    }

    /**
     * Loop output schema for core {@code OutputCallback}.
     *
     * <p>Python {@code IRConverter}: {@code output_schema = _convert_schema(node.get("outputs"))} —
     * the node-level declaration is authoritative and its references are passed through untouched.
     * The legacy {@code configs.output_schema} form keeps the name-guessing fallback for Studio
     * exports that predate node-level declarations.
     *
     * @param configs loop configs
     * @param bodyIds loop body ids in declaration order
     * @param declaredOutputs node-level {@code outputs} declaration (nullable)
     * @return core output schema
     */
    static Map<String, Object> toCoreOutputSchema(
            Map<String, Object> configs, List<String> bodyIds, Object declaredOutputs) {
        Optional<Map<String, Object>> declared = declaredOutputSchema(declaredOutputs);
        if (declared.isPresent()) {
            Map<String, Object> out = declared.get();
            normalizeLoopBodyRefs(out, bodyIds);
            return out;
        }
        Object schema = configs.getOrDefault("output_schema", configs.get("outputSchema"));
        Map<String, Object> out = new LinkedHashMap<>();
        String defaultNode = bodyIds.isEmpty() ? "body" : bodyIds.get(bodyIds.size() - 1);
        String resultNode = defaultNode;
        for (String id : bodyIds) {
            if ("msg".equals(id) || "body".equals(id) || id.contains("message")) {
                resultNode = id;
                break;
            }
        }
        if (!(schema instanceof Map<?, ?> m)) {
            return out;
        }
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String key = String.valueOf(e.getKey());
            Object raw = e.getValue();
            if (raw == null) {
                out.put(key, "${" + defaultNode + "." + key + "}");
                continue;
            }
            String v = String.valueOf(raw).trim();
            if (v.startsWith("${") && v.endsWith("}")) {
                out.put(key, v);
            } else if (v.contains(".")) {
                out.put(key, "${" + v + "}");
            } else if ("result".equals(v) || "answer".equals(v) || "text".equals(key)) {
                out.put(key, "${" + resultNode + "." + v + "}");
            } else {
                out.put(key, "${" + defaultNode + "." + v + "}");
            }
        }
        return out;
    }

    /**
     * Convert a node-level {@code outputs} declaration the way Python {@code _convert_schema} does:
     * values are taken as declared — no body-node name guessing — while {@code {path}} tokens and
     * {@code sourceType: reference} values are normalized to core {@code ${path}} refs.
     *
     * @param declared node-level {@code outputs} value
     * @return converted schema, or {@link Optional#empty()} when the declaration is absent/empty
     */
    private static Optional<Map<String, Object>> declaredOutputSchema(Object declared) {
        if (!(declared instanceof Map<?, ?> m) || m.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            out.put(String.valueOf(e.getKey()), convertDeclaredValue(e.getValue()));
        }
        // 真实 Studio 导出的节点级 outputs 是 {userFields: {…}} 信封。core OutputCallback 按
        // 声明 schema 的 key 逐轮取值（root = 格式 key 链），轮结果是 body 节点的 userFields
        // （扁平）——传信封会让取值链变成 ["userFields","result"]，逐轮取到 null。故在此展平
        // userFields 内层（systemFields 丢弃，与下游 ${node.userFields.key} 引用面一致）。
        if (out.get("userFields") instanceof Map<?, ?> ufMap) {
            Map<String, Object> flat = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : out.entrySet()) {
                if (!"userFields".equals(String.valueOf(e.getKey()))) {
                    flat.put(String.valueOf(e.getKey()), e.getValue());
                }
            }
            ufMap.forEach((k, v) -> flat.put(String.valueOf(k), v));
            return Optional.of(flat);
        }
        return Optional.of(out);
    }

    /**
     * 归一化 loop 声明输出里的 body 引用：{@code ${body.userFields.X}} → {@code ${body.X}}。
     *
     * <p>core 的轮结果（{@code OutputCallback.endRound} → {@code getNodeScopedInputs}）按声明
     * schema 的 ref 在<b>轮作用域</b>逐轮取值；该作用域里 body 节点产出是扁平 userFields
     * （实测 {@code ${body.result}} 命中、{@code ${body.userFields.result}} 为 null），而真实
     * Studio 导出普遍声明 {@code ${body.userFields.X}}（如 Loop 体 LLM 的
     * {@code ${node_llm2.userFields.raw_output}}）。仅对声明为 loop body 的节点做剥离，
     * 循环外节点引用保持原样。</p>
     *
     * @param schema 已转换的输出 schema（原地修改字符串 ref 值）
     * @param bodyIds loop body 节点 id 列表
     */
    private static void normalizeLoopBodyRefs(Map<String, Object> schema, List<String> bodyIds) {
        if (schema.isEmpty() || bodyIds == null || bodyIds.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Object> entry : schema.entrySet()) {
            if (entry.getValue() instanceof String ref) {
                entry.setValue(stripBodyUserFieldsSegment(ref, bodyIds));
            }
        }
    }

    private static String stripBodyUserFieldsSegment(String ref, List<String> bodyIds) {
        if (!ref.startsWith("${") || !ref.endsWith("}")) {
            return ref;
        }
        String inner = ref.substring(2, ref.length() - 1);
        for (String bodyId : bodyIds) {
            String prefix = bodyId + ".userFields.";
            if (inner.startsWith(prefix)) {
                return "${" + bodyId + "." + inner.substring(prefix.length()) + "}";
            }
        }
        return ref;
    }

    /**
     * Recursively convert a declared outputs value (Python {@code _convert_schema}).
     *
     * @param raw declared value
     * @return converted value
     */
    private static Object convertDeclaredValue(Object raw) {
        if (raw instanceof Map<?, ?> m) {
            Map<String, Object> converted = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                converted.put(String.valueOf(e.getKey()), convertDeclaredValue(e.getValue()));
            }
            Object sourceType = converted.get("sourceType");
            Object value = converted.get("value");
            if (value instanceof String s && "reference".equalsIgnoreCase(stringVal(sourceType))) {
                converted.put("value", referenceValue(s));
            }
            return converted;
        }
        if (raw instanceof List<?> list) {
            List<Object> converted = new ArrayList<>();
            for (Object item : list) {
                converted.add(convertDeclaredValue(item));
            }
            return converted;
        }
        if (raw instanceof String s) {
            return stringSchema(s);
        }
        return raw;
    }

    /**
     * String leaf of a declared schema — Python {@code _convert_string_schema}: an existing
     * {@code ${...}} ref is preserved, a {@code {path}} token becomes a {@code ${path}} ref, and any
     * other text stays a literal.
     *
     * @param value declared string
     * @return converted string
     */
    private static String stringSchema(String value) {
        if (value.startsWith("${") && value.endsWith("}")) {
            return value;
        }
        if (value.length() > 2 && value.startsWith("{") && value.endsWith("}")) {
            String path = value.substring(1, value.length() - 1);
            if (!path.contains("{") && !path.contains("}") && !path.isBlank()) {
                return referenceValue(path);
            }
        }
        return value;
    }

    /**
     * Normalize a reference path and wrap it as a core ref (Python {@code _convert_reference_value}).
     *
     * @param reference raw reference path
     * @return {@code ${path}} ref
     */
    private static String referenceValue(String reference) {
        List<String> segments = new ArrayList<>();
        for (String segment : reference.split("\\.")) {
            String trimmed = segment.trim();
            if (!trimmed.isEmpty()) {
                segments.add(trimmed);
            }
        }
        String normalized = String.join(".", segments);
        if (normalized.startsWith("${") && normalized.endsWith("}")) {
            return normalized;
        }
        return "${" + normalized + "}";
    }

    private static String resolveArrayKey(Map<String, Object> configs) {
        Object loopArray = configs.getOrDefault("loop_array", configs.get("loopArray"));
        if (loopArray instanceof Map<?, ?> map) {
            for (Object k : map.keySet()) {
                Object v = map.get(k);
                if (v instanceof List<?>) {
                    return String.valueOf(k);
                }
            }
        }
        if (loopArray instanceof List<?>) {
            return "item";
        }
        // Studio export: list is inputs.arrLoopVar; body uses ${<loopId>.arrLoopVar.item}.
        if (studioLoopValue(configs, null, STUDIO_ARR_LOOP_VAR).isPresent()
                || "array".equalsIgnoreCase(
                        mapLoopType(
                                stringVal(configs.getOrDefault("loop_type", configs.get("loopType")))))) {
            return STUDIO_ARR_LOOP_ITEM_KEY;
        }
        return "item";
    }

    /**
     * buildLoopInputs.
     *
     * @param configs configs
     * @param userFields userFields
     * @return result
     */
    public static Map<String, Object> buildLoopInputs(Map<String, Object> configs, Map<String, Object> userFields) {
        return buildLoopInputs(configs, userFields, null);
    }

    /**
     * Build core {@link LoopComponent} inputs from Studio loop configs and node inputs.
     *
     * <p>Studio export form prefers {@code inputs.arrLoopVar} / {@code numLoopVar} /
     * {@code intermediateLoopVar} (aligned with Python {@code ir_converter}); legacy
     * {@code configs.loop_array} / {@code loop_number} / {@code intermediate_var} remain as fallback.
     * {@code loopType} values {@code numLoop}/{@code arrayLoop}/{@code infiniteLoop} are mapped via
     * {@link #mapLoopType(String)} (Python {@code _LOOP_TYPE_MAP}).
     *
     * @param configs loop node configs
     * @param userFields seed userFields (intermediate merge)
     * @param nodeInputs resolved loop node inputs (may contain arrLoopVar beside userFields)
     * @return core loop inputs map
     */
    public static Map<String, Object> buildLoopInputs(
            Map<String, Object> configs, Map<String, Object> userFields, Map<String, Object> nodeInputs) {
        Map<String, Object> conf = configs == null ? Map.of() : configs;
        Map<String, Object> inputs = new LinkedHashMap<>();
        String loopType = stringVal(conf.getOrDefault("loop_type", conf.get("loopType")));
        if (loopType.isBlank()) {
            Object arr = conf.getOrDefault("loop_array", conf.get("loopArray"));
            if (arr == null) {
                arr = studioLoopValue(conf, nodeInputs, STUDIO_ARR_LOOP_VAR).orElse(null);
            }
            loopType = arr != null ? "array" : "number";
        }
        inputs.put("loop_type", mapLoopType(loopType));
        putLoopNumber(conf, nodeInputs, inputs);
        putLoopArray(conf, nodeInputs, inputs);
        putIntermediateVar(conf, userFields, nodeInputs, inputs);
        return inputs;
    }

    /**
     * Map Studio IR {@code loopType} to core loop type (Python {@code _LOOP_TYPE_MAP}).
     *
     * <p>Unknown values pass through unchanged so core-style {@code number}/{@code array}/
     * {@code always_true}/{@code expression} keep working.
     *
     * @param loopTypeIr IR or core loop type string
     * @return core {@code loop_type} value
     */
    public static String mapLoopType(String loopTypeIr) {
        if (loopTypeIr == null || loopTypeIr.isBlank()) {
            return "";
        }
        return LOOP_TYPE_MAP.getOrDefault(loopTypeIr, loopTypeIr);
    }

    private static void putLoopNumber(
            Map<String, Object> configs, Map<String, Object> nodeInputs, Map<String, Object> inputs) {
        Optional<Object> loopNumber = studioLoopValue(configs, nodeInputs, STUDIO_NUM_LOOP_VAR);
        Object resolved =
                loopNumber.orElseGet(
                        () ->
                                configs.getOrDefault(
                                        "loop_number",
                                        configs.getOrDefault(
                                                "loopNumber",
                                                configs.getOrDefault(
                                                        "maxIterations", configs.get("loopCount")))));
        if (resolved != null) {
            inputs.put("loop_number", resolved);
        }
    }

    private static void putLoopArray(
            Map<String, Object> configs, Map<String, Object> nodeInputs, Map<String, Object> inputs) {
        Optional<Object> arrLoopVar = studioLoopValue(configs, nodeInputs, STUDIO_ARR_LOOP_VAR);
        if (arrLoopVar.isPresent()) {
            Object raw = arrLoopVar.get();
            Object value = raw instanceof List<?> list ? new ArrayList<>(list) : raw;
            Map<String, Object> copy = new LinkedHashMap<>();
            copy.put(STUDIO_ARR_LOOP_ITEM_KEY, value);
            inputs.put("loop_array", copy);
            return;
        }
        Object loopArray = configs.getOrDefault("loop_array", configs.get("loopArray"));
        if (loopArray instanceof List<?> list) {
            inputs.put("loop_array", Map.of("item", new ArrayList<>(list)));
        } else if (loopArray instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((k, v) -> copy.put(String.valueOf(k), v));
            inputs.put("loop_array", copy);
        } else {
            String.valueOf(Boolean.FALSE);
        }
    }

    private static void putIntermediateVar(
            Map<String, Object> configs,
            Map<String, Object> userFields,
            Map<String, Object> nodeInputs,
            Map<String, Object> inputs) {
        Optional<Object> studioIntermediate =
                studioLoopValue(configs, nodeInputs, STUDIO_INTERMEDIATE_LOOP_VAR);
        if (studioIntermediate.isPresent()) {
            Map<String, Object> iv = new LinkedHashMap<>();
            iv.put(STUDIO_INTERMEDIATE_LOOP_VAR, studioIntermediate.get());
            mergeIntermediateSeeds(iv, userFields);
            inputs.put("intermediate_var", iv);
            return;
        }
        Object intermediate =
                configs.getOrDefault("intermediate_var", configs.get("intermediateVar"));
        if (intermediate instanceof Map<?, ?> im) {
            Map<String, Object> iv = new LinkedHashMap<>();
            im.forEach((k, v) -> iv.put(String.valueOf(k), v));
            mergeIntermediateSeeds(iv, userFields);
            inputs.put("intermediate_var", iv);
            return;
        }
        if (userFields == null || userFields.isEmpty()) {
            String.valueOf(Boolean.FALSE);
            return;
        }
        Map<String, Object> iv = seedIntermediateFromUserFields(userFields);
        if (!iv.isEmpty()) {
            inputs.put("intermediate_var", iv);
        }
    }

    /**
     * Resolve a Studio loop input id from node inputs, then {@code preDefinedFields.inputs}.
     *
     * @param configs loop configs
     * @param nodeInputs resolved node inputs (nullable)
     * @param fieldId Studio field id ({@code arrLoopVar} / {@code numLoopVar} / …)
     * @return value when present
     */
    private static Optional<Object> studioLoopValue(
            Map<String, Object> configs, Map<String, Object> nodeInputs, String fieldId) {
        if (nodeInputs != null && nodeInputs.containsKey(fieldId) && nodeInputs.get(fieldId) != null) {
            return Optional.of(nodeInputs.get(fieldId));
        }
        Object predefined = configs == null ? null : configs.get("preDefinedFields");
        if (!(predefined instanceof Map<?, ?> pd)) {
            return Optional.empty();
        }
        Object inputsObj = pd.get("inputs");
        if (!(inputsObj instanceof List<?> list)) {
            return Optional.empty();
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> field)) {
                continue;
            }
            if (!fieldId.equals(String.valueOf(field.get("id")))) {
                continue;
            }
            return Optional.ofNullable(field.get("value"));
        }
        return Optional.empty();
    }

    private static void mergeIntermediateSeeds(Map<String, Object> iv, Map<String, Object> userFields) {
        if (userFields == null) {
            return;
        }
        for (String k : iv.keySet()) {
            if (userFields.containsKey(k) && userFields.get(k) != null) {
                iv.put(k, userFields.get(k));
            }
        }
    }

    private static Map<String, Object> seedIntermediateFromUserFields(Map<String, Object> userFields) {
        Map<String, Object> iv = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : userFields.entrySet()) {
            if (!e.getKey().startsWith("__") && !(e.getValue() instanceof Map || e.getValue() instanceof List)) {
                iv.put(e.getKey(), e.getValue());
            }
        }
        return iv;
    }

    private static List<String> stringList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o != null) {
                    out.add(String.valueOf(o));
                }
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            out.add(s);
        } else {
            String.valueOf(Boolean.FALSE);
        }
        return out;
    }

    private static List<Conn> parseConnections(Object raw) {
        List<Conn> out = new ArrayList<>();
        if (!(raw instanceof List<?> list)) {
            return out;
        }
        for (Object item : list) {
            parseConnectionItem(item).ifPresent(out::add);
        }
        return out;
    }

    private static Optional<Conn> parseConnectionItem(Object item) {
        if (item instanceof Map<?, ?> m) {
            return parseMapConnection(m);
        }
        if (item instanceof List<?> pair && pair.size() >= 2) {
            return Optional.of(new Conn(String.valueOf(pair.get(0)), String.valueOf(pair.get(1)), null));
        }
        return Optional.empty();
    }

    private static Optional<Conn> parseMapConnection(Map<?, ?> m) {
        String branchId = null;
        Object from = firstPresent(m, "from", "src");
        Object to = firstPresent(m, "to", "dst");
        if (from == null || to == null) {
            Map<String, Object> source = asMap(m.get("source"));
            Map<String, Object> target = asMap(m.get("target"));
            from = source.get("componentId");
            to = target.get("componentId");
            branchId = stringVal(source.get("branchId"));
        }
        if (from == null || to == null) {
            return Optional.empty();
        }
        Object flatBranch = firstPresent(m, "branchId", "branch_id");
        if (branchId == null && flatBranch != null) {
            branchId = String.valueOf(flatBranch);
        }
        return Optional.of(new Conn(
                String.valueOf(from),
                String.valueOf(to),
                branchId == null || branchId.isBlank() ? null : branchId));
    }

    private static Object firstPresent(Map<?, ?> m, String... keys) {
        return firstPresentOpt(m, keys).orElse(null);
    }

    private static Optional<Object> firstPresentOpt(Map<?, ?> m, String... keys) {
        for (String k : keys) {
            if (m.containsKey(k) && m.get(k) != null) {
                return Optional.ofNullable(m.get(k));
            }
        }
        return Optional.empty();
    }

    private static String stringVal(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static Map<String, Object> asMap(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        map.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    /**
     * Assembled loop group.
     *
     * @param component core loop component
     * @param outputSchema resolved output schema
     * @param bodyIds loop body ids in declaration order
     * @param breakId break adapter id ({@code ""} when absent)
     * @param frame cross-iteration frame
     * @param declaredOutputs whether the node-level {@code outputs} declaration drove the schema
     * @param seedRef loop-state snapshot (inputs + intermediate vars); written by {@code FlowLoopNode}
     * @param iterationRef current loop iteration marker shared by all body adapters
     */
    public record AssembledLoop(
            LoopComponent component,
            Map<String, Object> outputSchema,
            List<String> bodyIds,
            String breakId,
            AtomicReference<Map<String, Object>> frame,
            boolean declaredOutputs,
            AtomicReference<Map<String, Object>> seedRef,
            AtomicReference<Object> iterationRef) {}

    private record Conn(String from, String to, String branchId) {}

    private record BranchRoute(String nodeId, String branchId) {}

    /**
     * Adapts a pre-built {@link ComponentExecutable} into a core {@link WorkflowComponent} for LoopGroup.
     */
    static final class StudioLoopBodyAdapter extends WorkflowComponent {
        private final ComponentExecutable child;
        private final NodeBuildContext ctx;
        private final AtomicReference<Map<String, Object>> frame;
        private final AtomicReference<Map<String, Object>> seedRef;
        private final AtomicReference<Object> iterationRef;
        private final String loopNodeId;
        private final String bodyNodeId;
        private final Map<String, Object> inputsSchema;

        StudioLoopBodyAdapter(
                ComponentExecutable child,
                NodeBuildContext ctx,
                AtomicReference<Map<String, Object>> frame,
                String loopNodeId,
                String bodyNodeId,
                Map<String, Object> inputsSchema) {
            this(child, ctx, frame, loopNodeId, bodyNodeId, inputsSchema, null, null);
        }

        StudioLoopBodyAdapter(
                ComponentExecutable child,
                NodeBuildContext ctx,
                AtomicReference<Map<String, Object>> frame,
                String loopNodeId,
                String bodyNodeId,
                Map<String, Object> inputsSchema,
                AtomicReference<Map<String, Object>> seedRef,
                AtomicReference<Object> iterationRef) {
            this.child = child;
            this.ctx = ctx;
            this.frame = frame;
            this.seedRef = seedRef;
            this.iterationRef = iterationRef;
            this.loopNodeId = loopNodeId;
            this.bodyNodeId = bodyNodeId;
            this.inputsSchema = inputsSchema == null ? Map.of() : inputsSchema;
        }

        @Override
        public void addComponent(Graph graph, String nodeId, boolean waitForAll) {
            graph.addNode(nodeId, this, waitForAll);
            if (child instanceof FlowBranchNode branch) {
                // Python LoopGroup body keeps the real BranchComponent router: conditional
                // edges must be registered on the adapter's vertex, otherwise ordinary edges
                // fan out every branch target (QA default lane + LLM lane run together).
                graph.addConditionalEdges(nodeId, branch.router());
            }
        }

        @Override
        @SuppressWarnings("unchecked")
        public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
            Map<String, Object> merged = bodyInputs(inputs, session);
            try {
                Object out = child.invoke(Map.of("userFields", DeepCopies.map(merged)), session, context);
                Map<String, Object> uf = extractUserFields(out);
                if (uf.isEmpty() && ctx != null && ctx.variableScope() != null) {
                    uf = new LinkedHashMap<>(ctx.variableScope().snapshot());
                }
                Map<String, Object> next = new LinkedHashMap<>(merged);
                next.putAll(uf);
                if (!uf.isEmpty() && bodyNodeId != null && !bodyNodeId.isBlank()) {
                    // Python loop body state exposes sibling node outputs as
                    // ${node_x.userFields.y}; carry a node-scoped bag in the frame so later
                    // body nodes (loop setVariable) can resolve those refs.
                    Map<String, Object> nodeBag = new LinkedHashMap<>();
                    nodeBag.put("userFields", new LinkedHashMap<>(uf));
                    next.put(bodyNodeId, nodeBag);
                }
                frame.set(next);
                return new LinkedHashMap<>(uf);
            } catch (NullPointerException | ClassCastException
                | IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException e) {
                throw e;
            } catch (Exception e) {
                return StudioLoopBodyAdapter.<RuntimeException>sneakyThrow(e);
            }
        }

        @SuppressWarnings("unchecked")
        private static <T extends Throwable> Object sneakyThrow(Throwable failure) throws T {
            throw (T) failure;
        }

        @Override
        public Iterator<Object> stream(Object inputs, NodeSessionApi session, ModelContext context) {
            Map<String, Object> merged = bodyInputs(inputs, session);
            Iterator<Object> chunked =
                    child.stream(Map.of("userFields", DeepCopies.map(merged)), session, context);
            return new FrameCapturingIterator(chunked, merged);
        }

        /**
         * Build the userFields bag for one body-node execution (frame + loop inputs + session).
         *
         * @param inputs core-resolved body inputs
         * @param session body node session (nullable in tests)
         * @return merged body userFields
         */
        private Map<String, Object> bodyInputs(Object inputs, NodeSessionApi session) {
            Map<String, Object> base = frame.get();
            if (base == null) {
                base = new LinkedHashMap<>();
            }
            Optional<Object> sessionIndex = loopIterationIndex(inputs, session);
            Object index;
            if (sessionIndex.isPresent()) {
                index = sessionIndex.get();
            } else {
                // core resolves the loop body schema ${<loop>.index} to null on the first body
                // entry of a new loop invocation (the loop has not published index yet). A body
                // condition such as ${<loop>.index} == 0 must still see round 0; within one
                // invocation the frame marker carries the current round afterwards.
                index = iterationRef == null ? null : iterationRef.get();
            }
            if (index == null) {
                index = 0;
            }
            Object previousIteration = iterationRef == null ? null : iterationRef.get();
            if (iterationRef != null && previousIteration != null
                    && !Objects.equals(String.valueOf(index),
                            String.valueOf(previousIteration))) {
                // New iteration: Python invokes the loop body as a fresh sub-workflow scope.
                // Only loop-state keys survive; body outputs (top-level values and node bags)
                // are dropped. Seed keys keep their current value so intermediate vars still
                // accumulate across rounds.
                base = clearBodyState(base);
            }
            if (iterationRef != null) {
                iterationRef.set(index);
            }
            Map<String, Object> merged = new LinkedHashMap<>(base);
            mergeResolvedInputs(merged, inputs, session);
            if (index != null && merged.get("index") == null) {
                merged.put("index", index);
                exposeLoopScopedIndex(merged);
            }
            return merged;
        }

        /**
         * Clear body state for a new iteration, keeping only loop-state seed keys.
         *
         * @param base current body frame
         * @return cleared body frame (also stored on the shared frame reference)
         */
        private Map<String, Object> clearBodyState(Map<String, Object> base) {
            Map<String, Object> seed = seedRef == null ? null : seedRef.get();
            if (seed == null) {
                Map<String, Object> cleared = new LinkedHashMap<>(base);
                frame.set(cleared);
                return cleared;
            }
            Map<String, Object> cleared = new LinkedHashMap<>();
            for (String key : seed.keySet()) {
                if (base.containsKey(key)) {
                    cleared.put(key, base.get(key));
                }
            }
            frame.set(cleared);
            return cleared;
        }

        /**
         * Collect everything a body node sees: LoopGroup-resolved inputs, sibling schema refs,
         * session state and loop-scoped aliases.
         *
         * @param merged mutable body userFields bag
         * @param inputs core-resolved body inputs
         * @param session body node session (nullable in tests)
         */
        private void mergeResolvedInputs(
                Map<String, Object> merged, Object inputs, NodeSessionApi session) {
            mergeLoopBodyInputs(merged, inputs);
            applySchemaRefs(merged, session);
            if (session != null) {
                enrichFromSession(merged, session);
            }
            aliasCurrentArrayItem(merged);
            exposeLoopScopedIndex(merged);
        }

        /**
         * Current loop iteration marker: session state is authoritative (the loop component
         * increments it per iteration); {@code inputs} only serve mock/unit-test sessions where
         * the body schema carries {@code index} directly.
         *
         * @param inputs core-resolved body inputs
         * @param session body node session (nullable in tests)
         * @return current iteration index when available
         */
        private Optional<Object> loopIterationIndex(Object inputs, NodeSessionApi session) {
            Optional<Object> fromSession = sessionStateValue(session, "index");
            if (fromSession.isPresent()) {
                return fromSession;
            }
            if (inputs instanceof Map<?, ?> in
                    && in.get("userFields") instanceof Map<?, ?> uf
                    && uf.get("index") != null) {
                return Optional.of(uf.get("index"));
            }
            if (inputs instanceof Map<?, ?> in && in.get("index") != null) {
                return Optional.of(in.get("index"));
            }
            return Optional.empty();
        }

        private static Optional<Object> sessionStateValue(NodeSessionApi session, String key) {
            if (session == null) {
                return Optional.empty();
            }
            try {
                Object value = session.getState(key);
                if (value == null && session.getInner() != null
                        && session.getInner().state() != null) {
                    value = session.getInner().state().get(key);
                }
                if (value == null && session.getInner()
                        instanceof com.openjiuwen.core.session.internal.NodeSession node
                        && node.parent() != null && node.parent().state() != null) {
                    value = node.parent().state().get(key);
                }
                return Optional.ofNullable(value);
            } catch (IllegalStateException | ClassCastException
                    | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
                return Optional.empty();
            }
        }

        /**
         * Resolve loop-body sibling refs ({@code ${node_x.userFields.y}}) from the frame when
         * core cannot see them in the LoopGroup scope (streaming LLM outputs are the common
         * case). Core-resolved schema entries keep precedence.
         *
         * <p>LoopGroup.addWorkflowComp drops the per-child inputs schema (core's overload
         * ignores it), so this adapter is the resolver for body nodes. That includes
         * {@code ${MEMORY_VARIABLE.x}} / {@code ${node_start.memory.x}} refs: the frame carries
         * a loop setVariable's writes as flat dotted keys (e.g. {@code MEMORY_VARIABLE.QuerySrcCheck}),
         * which a nested path walk cannot reach — resolve those keys and the live session
         * memory explicitly (dryrun case28 resume).</p>
         *
         * @param merged mutable body userFields bag
         * @param session body node session (nullable in tests)
         */
        private void applySchemaRefs(Map<String, Object> merged, NodeSessionApi session) {
            Map<String, Object> refs = inputsSchema;
            if (inputsSchema.get("userFields") instanceof Map<?, ?> userFields) {
                refs = asMap(userFields);
            }
            for (Map.Entry<String, Object> entry : refs.entrySet()) {
                Object existing = merged.get(entry.getKey());
                if (existing != null) {
                    continue;
                }
                if (!(entry.getValue() instanceof String ref)) {
                    continue;
                }
                String text = ref.trim();
                if (!text.startsWith("${") || !text.endsWith("}")) {
                    continue;
                }
                String path = text.substring(2, text.length() - 1).trim();
                resolveSchemaRef(merged, path, session)
                        .ifPresent(value -> merged.put(entry.getKey(), value));
            }
        }

        private static Optional<Object> resolveSchemaRef(
                Map<String, Object> merged, String path, NodeSessionApi session) {
            // Loop setVariable returns its writes under flat dotted keys in the body frame.
            if (merged.containsKey(path)) {
                return Optional.ofNullable(merged.get(path));
            }
            Optional<Object> nested = PathResolver.get(merged, path);
            if (nested.isPresent()) {
                return nested;
            }
            return memoryRefValue(path, session);
        }

        private static Optional<Object> memoryRefValue(String path, NodeSessionApi session) {
            if (session == null) {
                return Optional.empty();
            }
            String varPath;
            if (path.startsWith("MEMORY_VARIABLE.")) {
                varPath = path.substring("MEMORY_VARIABLE.".length());
            } else if (path.startsWith("node_start.memory.")) {
                varPath = path.substring("node_start.memory.".length());
            } else {
                return Optional.empty();
            }
            try {
                Object direct = session.getGlobalState("MEMORY_VARIABLE." + varPath);
                if (direct != null) {
                    return Optional.of(direct);
                }
                Object memory = session.getGlobalState("MEMORY_VARIABLE");
                if (memory instanceof Map<?, ?>) {
                    return PathResolver.get(asMap(memory), varPath);
                }
            } catch (IllegalStateException | ClassCastException
                    | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
                // mock / incomplete session
            }
            return Optional.empty();
        }

        /**
         * Passes child stream frames through and captures the finished stream output into the
         * cross-iteration frame (the invoke path updates the frame from the return value).
         */
        private final class FrameCapturingIterator implements Iterator<Object> {
            private final Iterator<Object> inner;
            private final Map<String, Object> merged;
            private boolean captured;

            FrameCapturingIterator(Iterator<Object> inner, Map<String, Object> merged) {
                this.inner = inner;
                this.merged = merged;
            }

            @Override
            public boolean hasNext() {
                boolean more = inner.hasNext();
                if (!more) {
                    capture();
                }
                return more;
            }

            @Override
            public Object next() {
                Object chunk = inner.next();
                if (!inner.hasNext()) {
                    capture();
                }
                return chunk;
            }

            private void capture() {
                if (captured) {
                    return;
                }
                captured = true;
                Map<String, Object> uf = streamedUserFields();
                if (uf.isEmpty() && ctx != null && ctx.variableScope() != null) {
                    uf = new LinkedHashMap<>(ctx.variableScope().snapshot());
                }
                if (uf.isEmpty()) {
                    return;
                }
                Map<String, Object> next = new LinkedHashMap<>(merged);
                next.putAll(uf);
                if (bodyNodeId != null && !bodyNodeId.isBlank()) {
                    Map<String, Object> nodeBag = new LinkedHashMap<>();
                    nodeBag.put("userFields", new LinkedHashMap<>(uf));
                    next.put(bodyNodeId, nodeBag);
                }
                frame.set(next);
            }

            private Map<String, Object> streamedUserFields() {
                if (child instanceof Vertex.StreamOutputProvider provider) {
                    Map<String, Object> out = provider.getStreamOutput();
                    if (out != null && !out.isEmpty()) {
                        return extractUserFields(out);
                    }
                }
                return Map.of();
            }
        }

        /**
         * Merge LoopGroup-resolved body inputs into the frame map.
         *
         * <p>Studio export schemas are nested {@code {userFields: {query: …}}}. Flatten that
         * envelope so child nodes see {@code query} at the userFields root (otherwise
         * {@code {{query}}} renders empty — SIT e3b).
         *
         * @param merged mutable frame bag
         * @param inputs Core-resolved loop body inputs
         */
        private static void mergeLoopBodyInputs(Map<String, Object> merged, Object inputs) {
            if (!(inputs instanceof Map<?, ?> in)) {
                return;
            }
            Object uf = in.get("userFields");
            if (uf instanceof Map<?, ?> um) {
                um.forEach((k, v) -> {
                    if (v != null) {
                        merged.put(String.valueOf(k), v);
                    }
                });
                in.forEach((k, v) -> {
                    if (v != null && !"userFields".equals(String.valueOf(k))) {
                        merged.put(String.valueOf(k), v);
                    }
                });
                return;
            }
            in.forEach((k, v) -> {
                if (v != null) {
                    merged.put(String.valueOf(k), v);
                }
            });
        }

        /**
         * Studio loop-body conditions reference the enclosing loop as {@code ${<loopId>.index}}.
         * Core resolves the body schema as {@code index}, so expose the loop-scoped bag under
         * the same userFields map for {@link com.openjiuwen.studio.dsl.util.ConditionEvaluator}.
         *
         * @param merged mutable frame bag
         */
        private void exposeLoopScopedIndex(Map<String, Object> merged) {
            if (loopNodeId == null || loopNodeId.isBlank()) {
                return;
            }
            Object index = merged.get("index");
            if (index == null) {
                return;
            }
            Map<String, Object> loopBag = new LinkedHashMap<>();
            loopBag.put("index", index);
            merged.put(loopNodeId, loopBag);
        }

        /**
         * When Studio body binds {@code query} but Core only exposed {@code arrLoopVar.item}/{@code item},
         * copy the current element onto common aliases used by templates.
         *
         * @param merged mutable frame bag
         */
        private static void aliasCurrentArrayItem(Map<String, Object> merged) {
            Object item = merged.get("arrLoopVar.item");
            if (item == null || String.valueOf(item).isBlank()) {
                item = merged.get("item");
            }
            if (item == null || String.valueOf(item).isBlank()) {
                return;
            }
            merged.putIfAbsent("item", item);
            merged.putIfAbsent("arrLoopVar.item", item);
            Object query = merged.get("query");
            if (query == null || String.valueOf(query).isBlank()) {
                merged.put("query", item);
            }
        }

        private static void enrichFromSession(Map<String, Object> merged, NodeSessionApi session) {
            for (String k : List.of("item", "index", "arrLoopVar.item")) {
                Object existing = merged.get(k);
                if (existing != null && !String.valueOf(existing).isBlank()) {
                    continue;
                }
                try {
                    Object v = session.getState(k);
                    if (v == null && session.getInner() != null && session.getInner().state() != null) {
                        v = session.getInner().state().get(k);
                    }
                    if (v == null && session.getInner() instanceof com.openjiuwen.core.session.internal.NodeSession) {
                        com.openjiuwen.core.session.internal.NodeSession ns =
                                (com.openjiuwen.core.session.internal.NodeSession) session.getInner();
                        if (ns.parent() != null && ns.parent().state() != null) {
                            v = ns.parent().state().get(k);
                        }
                    }
                    if (v != null) {
                        merged.put(k, v);
                    }
                } catch (IllegalStateException | ClassCastException
                        | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
                    // soft
                }
            }
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> extractUserFields(Object out) {
            if (!(out instanceof Map<?, ?> m)) {
                return Map.of();
            }
            Object uf = m.get("userFields");
            if (uf instanceof Map<?, ?> um) {
                Map<String, Object> copy = new LinkedHashMap<>();
                um.forEach((k, v) -> copy.put(String.valueOf(k), v));
                return copy;
            }
            Map<String, Object> copy = new LinkedHashMap<>();
            m.forEach((k, v) -> copy.put(String.valueOf(k), v));
            return copy;
        }
    }

    static final class StudioLoopBreakAdapter extends LoopBreakComponent {
        private final Object breakCond;
        private final AtomicReference<Map<String, Object>> frame;

        StudioLoopBreakAdapter(Object breakCond, AtomicReference<Map<String, Object>> frame) {
            this.breakCond = breakCond;
            this.frame = frame;
        }

        @Override
        public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
            Map<String, Object> env = breakEnv(frame, inputs, session);
            boolean matched = ConditionEvaluator.matches(breakCond, env);
            if (matched || Boolean.TRUE.equals(env.get("__break__"))) {
                return super.invoke(inputs, session, context);
            }
            return Map.of();
        }

        /**
         * Evaluation environment for the loop break expression: frame values + core inputs +
         * live session memory. Python evaluates the break condition against the loop session
         * state, so {@code ${node_start.memory.classification_id}} sees the value written by a
         * body setVariable via {@code update_global}. Without the memory bags the ref resolves
         * to None and a memory-driven break never fires (dryrun case2 loop restart).
         *
         * @param frame cross-iteration frame
         * @param inputs core-provided break inputs
         * @param session loop body session (nullable in tests)
         * @return mutable evaluation map
         */
        static Map<String, Object> breakEnv(
                AtomicReference<Map<String, Object>> frame, Object inputs, NodeSessionApi session) {
            Map<String, Object> env = new LinkedHashMap<>();
            if (frame != null && frame.get() != null) {
                env.putAll(frame.get());
            }
            if (inputs instanceof Map<?, ?> in) {
                in.forEach((k, v) -> env.put(String.valueOf(k), v));
            }
            Map<String, Object> memory = liveMemory(session);
            if (!memory.isEmpty()) {
                env.put("MEMORY_VARIABLE", memory);
                Map<String, Object> nodeStart = new LinkedHashMap<>();
                if (env.get("node_start") instanceof Map<?, ?> existing
                        && existing.get("memory") instanceof Map<?, ?> oldMemory) {
                    oldMemory.forEach((k, v) -> nodeStart.put(String.valueOf(k), v));
                }
                nodeStart.put("memory", memory);
                env.put("node_start", nodeStart);
            }
            return env;
        }

        private static Map<String, Object> liveMemory(NodeSessionApi session) {
            if (session == null) {
                return Map.of();
            }
            try {
                Object raw = session.getGlobalState("MEMORY_VARIABLE");
                if (raw instanceof Map<?, ?> map) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    map.forEach((k, v) -> out.put(String.valueOf(k), v));
                    return out;
                }
            } catch (IllegalStateException | ClassCastException
                    | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
                // mock / no session state
            }
            return Map.of();
        }
    }
}

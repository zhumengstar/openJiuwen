/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.common.constants.Constant;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.graph.pregel.PregelConfig;
import com.openjiuwen.core.graph.pregel.PregelConstants;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.components.flow.loop.LoopComponent;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.adapter.control.StudioLoopGroupAssembler;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.exec.RuntimeSessionBridge;
import com.openjiuwen.studio.dsl.model.NodePayload;
import com.openjiuwen.studio.dsl.util.DeepCopies;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Public loop node.
 *
 * @since 0.1.1
 */
public final class FlowLoopNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.loop";

    private final Map<String, Object> configs;
    private final StudioLoopGroupAssembler.AssembledLoop assembled;
    private final NodeBuildContext ctx;

    /**
     * FlowLoopNode.
     *
     * @param nodeId node id
     * @param configs IR configs
     * @param assembled prebuilt loop group
     * @param ctx build context
     */
    public FlowLoopNode(
            String nodeId,
            Map<String, Object> configs,
            StudioLoopGroupAssembler.AssembledLoop assembled,
            NodeBuildContext ctx) {
        super(nodeId, IR_TYPE);
        applyExceptionProcess(configs);
        this.configs = configs == null ? Map.of() : configs;
        this.assembled = assembled;
        this.ctx = ctx;
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        Map<String, Object> uf = new LinkedHashMap<>(userFieldsOf(inputs));
        Map<String, Object> nodeConfigs = this.configs == null ? Map.of() : this.configs;

        Map<String, Object> seed = new LinkedHashMap<>(uf);
        Object intermediate =
                nodeConfigs.getOrDefault("intermediate_var", nodeConfigs.get("intermediateVar"));
        if (intermediate instanceof Map<?, ?> m) {
            m.forEach((k, v) -> seed.putIfAbsent(String.valueOf(k), v));
        }
        frame().set(seed);
        if (assembled != null) {
            // Per-iteration reset baseline: Python runs each loop iteration as a fresh body
            // scope; only loop-state keys (inputs + intermediate vars) survive a new round.
            assembled.seedRef().set(DeepCopies.map(seed));
            assembled.iterationRef().set(null);
        }

        LoopComponent loop = assembled.component();

        Map<String, Object> loopInputs = StudioLoopGroupAssembler.buildLoopInputs(nodeConfigs, seed, inputs);
        Map<String, Object> wrapped = new LinkedHashMap<>();
        wrapped.put(Constant.INPUTS_KEY, loopInputs);
        wrapped.put(Constant.CONFIG_KEY, innerPregelConfig(loopInputs, session));

        NodeSessionApi loopSession = ensureSession(session, nodeId);
        // core 0.1.17：PregelGraph.compile 只对 VertexSession 形态 init 节点（NodeSession
        // 会被跳过，Vertex.session 保持 null 触发 Map.of NPE）——loop 执行会话须经
        // WorkflowRuntimeSession.nodeSession 桥接（官方 LoopGroup.invoke 同款前提）。
        // nodeSession 对普通 base 新建空 state 会丢弃 caller state（issue #203 分叉一），
        // 先经 RuntimeSessionBridge 匿名桥活共享 bucket，${_request} 写才对 caller 可见
        com.openjiuwen.core.session.BaseSession loopBase = loopSession != null
                ? loopSession.getInner()
                : new WorkflowSession("studio-loop-wf", null, null, InMemoryState.create(), null);
        Object raw = loop.invoke(wrapped,
                com.openjiuwen.core.workflow.internal.WorkflowRuntimeSession.nodeSession(
                        RuntimeSessionBridge.anonymous(loopBase), nodeId == null ? "loop" : nodeId),
                context);

        Map<String, Object> outUf = new LinkedHashMap<>(seed);
        Map<String, Object> latest = frame().get();
        if (latest != null) {
            outUf.putAll(latest);
        }
        mergeLoopResult(outUf, raw, assembled.outputSchema(), assembled.declaredOutputs());
        applyLoopCountConvenience(outUf, loopInputs);
        return NodePayload.userFields(outUf);
    }

    /**
     * Inner-graph Pregel config for the loop body.
     *
     * <p>core decides whether a GraphInterrupt is surfaced or swallowed by
     * {@code parentNs == null} (top level returns a status map, nested rethrows). The loop body
     * is a nested graph — Python {@code LoopComponent} passes an {@code InnerPregelConfig} with
     * {@code parent_ns} set. Without it a QA/questioner interrupt inside a loop is converted to
     * a normal result and the parent workflow keeps running.</p>
     *
     * @param loopInputs loop input envelope (unused, kept for call symmetry)
     * @param session caller node session (nullable in tests)
     * @return nested pregel config with a stable namespace
     */
    private PregelConfig innerPregelConfig(Map<String, Object> loopInputs, NodeSessionApi session) {
        String sessionId = session == null ? null : session.getSessionId();
        String base = sessionId == null || sessionId.isBlank() ? "studio-loop" : sessionId;
        String componentId = nodeId == null || nodeId.isBlank() ? "loop" : nodeId;
        PregelConfig config = new PregelConfig(
                base, componentId, PregelConstants.MAX_RECURSIVE_LIMIT);
        config.setParentNs(componentId);
        return config;
    }

    private AtomicReference<Map<String, Object>> frame() {
        AtomicReference<Map<String, Object>> shared = assembled == null ? null : assembled.frame();
        return shared == null ? new AtomicReference<>(new LinkedHashMap<>()) : shared;
    }

    /**
     * Assembled loop group (core {@link LoopComponent}, resolved output schema, body ids, wiring).
     *
     * @return assembled loop (never null)
     */
    public StudioLoopGroupAssembler.AssembledLoop assembledLoop() {
        return assembled;
    }

    private static void applyLoopCountConvenience(
            Map<String, Object> outUf, Map<String, Object> loopInputs) {
        Object collected = outUf.get("text");
        if (collected instanceof List<?> list) {
            outUf.putIfAbsent("loopCount", list.size());
            List<Object> iterations = new ArrayList<>();
            for (int i = 0; i < list.size(); i++) {
                Map<String, Object> rec = new LinkedHashMap<>();
                rec.put("index", i);
                rec.put("bodyOutput", Map.of("result", list.get(i)));
                iterations.add(rec);
            }
            outUf.putIfAbsent("loopOutputs", iterations);
        } else if (outUf.get("total") instanceof List<?> totals) {
            outUf.putIfAbsent("loopCount", totals.size());
        } else {
            String.valueOf(Boolean.FALSE);
        }
        if (outUf.get("loopCount") == null) {
            Object n = loopInputs.get("loop_number");
            if (n instanceof Number num) {
                outUf.put("loopCount", num.intValue());
            } else if (loopInputs.get("loop_array") instanceof Map<?, ?> am) {
                int min = Integer.MAX_VALUE;
                for (Object v : am.values()) {
                    if (v instanceof List<?> list) {
                        min = Math.min(min, list.size());
                    }
                }
                if (min != Integer.MAX_VALUE) {
                    outUf.put("loopCount", min);
                }
            } else {
                String.valueOf(Boolean.FALSE);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void mergeLoopResult(
            Map<String, Object> outUf,
            Object raw,
            Map<String, Object> outputSchema,
            boolean declaredOutputs) {
        if (raw == null) {
            return;
        }
        Map<String, Object> resultMap;
        if (raw instanceof Map<?, ?> m) {
            resultMap = new LinkedHashMap<>();
            m.forEach((k, v) -> resultMap.put(String.valueOf(k), v));
        } else {
            return;
        }
        if (declaredOutputs) {
            // Python IRConverter: node.get("outputs") is authoritative and core OutputCallback
            // already aggregated exactly those keys — do not re-map them through the legacy
            // output/answer/text envelope heuristics.
            // 真实 Studio 导出的节点级 outputs 是 {userFields: {…}} 信封（Python
            // OutputCallback._generate_output 按信封聚合，core 同形返回）：下游引用形如
            // ${node_loop.userFields.result}，故内层 userFields 须展平进本节点 userFields——
            // 否则聚合结果嵌套成 userFields.userFields.result，引用 miss（loop 产出丢失）。
            Object envelope = resultMap.get("userFields");
            if (envelope instanceof Map<?, ?> ufMap) {
                ufMap.forEach((k, v) -> outUf.put(String.valueOf(k), v));
            }
            for (String key : outputSchema.keySet()) {
                if ("userFields".equals(key) || !resultMap.containsKey(key)) {
                    continue;
                }
                outUf.put(key, resultMap.get(key));
            }
            return;
        }
        Object nested = resultMap.get("output");
        if (nested instanceof Map<?, ?> nm) {
            nm.forEach((k, v) -> outUf.put(String.valueOf(k), v));
        }
        Object answer = resultMap.get("answer");
        if (answer instanceof Map<?, ?> am) {
            Object output = am.get("output");
            if (output instanceof Map<?, ?> om) {
                om.forEach((k, v) -> outUf.put(String.valueOf(k), v));
            } else {
                am.forEach((k, v) -> outUf.put(String.valueOf(k), v));
            }
        }
        for (String key : outputSchema.keySet()) {
            if (resultMap.containsKey(key)) {
                outUf.put(key, resultMap.get(key));
            }
        }
        resultMap.forEach((k, v) -> {
            if (v instanceof List || (outputSchema.containsKey(k) && !outUf.containsKey(k))) {
                outUf.put(k, v);
            }
        });
    }

    private static NodeSessionApi ensureSession(NodeSessionApi session, String nodeId) {
        if (session != null) {
            try {
                if (session.getInner() != null) {
                    return session;
                }
            } catch (RuntimeException | Error ignored) {
                // mock / incomplete session
            }
        }
        WorkflowSession wf =
                new WorkflowSession("studio-loop-wf", null, null, InMemoryState.create(), null);
        return new NodeSessionApi(new NodeSession(wf, nodeId == null ? "loop" : nodeId));
    }
}

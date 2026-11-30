/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.testsupport;

import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.adapter.control.StudioLoopGroupAssembler;
import com.openjiuwen.studio.dsl.adapter.control.StudioSubWorkflowAssembler;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.flowsubworkflow.FlowSubWorkflowConfig;
import com.openjiuwen.studio.dsl.flowsubworkflow.FlowSubWorkflowEngine;
import com.openjiuwen.studio.dsl.nodes.FlowAgentNode;
import com.openjiuwen.studio.dsl.nodes.FlowCodeNode;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowExceptionNode;
import com.openjiuwen.studio.dsl.nodes.FlowInputNode;
import com.openjiuwen.studio.dsl.nodes.FlowLlmNode;
import com.openjiuwen.studio.dsl.nodes.FlowLoopNode;
import com.openjiuwen.studio.dsl.nodes.FlowMessageNode;
import com.openjiuwen.studio.dsl.nodes.FlowPluginNode;
import com.openjiuwen.studio.dsl.nodes.FlowQuestionerNode;
import com.openjiuwen.studio.dsl.nodes.FlowSetVariableNode;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;
import com.openjiuwen.studio.dsl.nodes.FlowSubWorkflowNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Test helpers for assembling sub-workflows and loops from explicit {@code Flow*Node} instances.
 *
 * @since 2026-08-29
 */
public final class AssemblyTestSupport {
    private AssemblyTestSupport() {}

    /**
     * assembleChild.
     *
     * @param workflowId workflowId
     * @param children children
     * @param nestNodeId nestNodeId
     * @param ctx ctx
     * @return result
     */
    public static StudioSubWorkflowAssembler.AssembledSub assembleChild(
            String workflowId,
            List<StudioSubWorkflowAssembler.OrderedChild> children,
            String nestNodeId,
            NodeBuildContext ctx) {
        AtomicReference<Map<String, Object>> frame = new AtomicReference<>(new LinkedHashMap<>());
        return StudioSubWorkflowAssembler.assemble(workflowId, children, nestNodeId, ctx, frame);
    }

    /**
     * assembleChild.
     *
     * @param workflowId workflowId
     * @param children children
     * @param ctx ctx
     * @return result
     */
    public static StudioSubWorkflowAssembler.AssembledSub assembleChild(
            String workflowId,
            List<StudioSubWorkflowAssembler.OrderedChild> children,
            NodeBuildContext ctx) {
        return assembleChild(workflowId, children, "test-nest", ctx);
    }

    /**
     * subWorkflowNode.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @param assembled assembled
     * @param childCtx childCtx
     * @return result
     */
    public static FlowSubWorkflowNode subWorkflowNode(
            String nodeId,
            Map<String, Object> configs,
            StudioSubWorkflowAssembler.AssembledSub assembled,
            NodeBuildContext childCtx) {
        FlowSubWorkflowConfig config = FlowSubWorkflowConfig.fromNodeConfigs(nodeId, configs);
        return new FlowSubWorkflowNode(
                nodeId,
                configs,
                assembled,
                childCtx,
                new FlowSubWorkflowEngine(config));
    }

    /**
     * assembleLoop.
     *
     * @param loopNodeId loopNodeId
     * @param configs configs
     * @param body body
     * @param ctx ctx
     * @return result
     */
    public static StudioLoopGroupAssembler.AssembledLoop assembleLoop(
            String loopNodeId,
            Map<String, Object> configs,
            List<StudioLoopGroupAssembler.OrderedLoopBodyChild> body,
            NodeBuildContext ctx) {
        AtomicReference<Map<String, Object>> frame = new AtomicReference<>(new LinkedHashMap<>());
        return StudioLoopGroupAssembler.assemble(loopNodeId, configs, body, ctx, frame);
    }

    /**
     * loopNode.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @param body body
     * @param ctx ctx
     * @return result
     */
    public static FlowLoopNode loopNode(
            String nodeId,
            Map<String, Object> configs,
            List<StudioLoopGroupAssembler.OrderedLoopBodyChild> body,
            NodeBuildContext ctx) {
        return new FlowLoopNode(nodeId, configs, assembleLoop(nodeId, configs, body, ctx), ctx);
    }

    /**
     * subWorkflowNode.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @param children children
     * @param parentCtx parentCtx
     * @return result
     */
    public static FlowSubWorkflowNode subWorkflowNode(
            String nodeId,
            Map<String, Object> configs,
            List<StudioSubWorkflowAssembler.OrderedChild> children,
            NodeBuildContext parentCtx) {
        parentCtx.requireNestingAllowed(nodeId, "jiuwen.subWorkflow");
        String wfId = String.valueOf(configs.getOrDefault("workflowId", nodeId));
        NodeBuildContext childCtx = parentCtx.childDepth();
        return subWorkflowNode(
                nodeId,
                configs,
                assembleChild(wfId, children, nodeId, childCtx),
                childCtx);
    }

    /**
     * Build sub-workflow children with the same {@link NodeBuildContext} used for assembly
     * (required when body nodes capture {@code variableScope()} from child depth).
     *
     * @param nodeId nodeId
     * @param configs configs
     * @param children children
     * @param parentCtx parentCtx
     * @return result
     */
    public static FlowSubWorkflowNode subWorkflowNode(
            String nodeId,
            Map<String, Object> configs,
            java.util.function.Function<NodeBuildContext, List<StudioSubWorkflowAssembler.OrderedChild>> children,
            NodeBuildContext parentCtx) {
        parentCtx.requireNestingAllowed(nodeId, "jiuwen.subWorkflow");
        NodeBuildContext childCtx = parentCtx.childDepth();
        String wfId = String.valueOf(configs.getOrDefault("workflowId", nodeId));
        return subWorkflowNode(
                nodeId,
                configs,
                assembleChild(wfId, children.apply(childCtx), nodeId, childCtx),
                childCtx);
    }

    /**
     * ordered.
     *
     * @param id id
     * @param exec exec
     * @param rest id/exec pairs
     * @return result
     */
    public static List<StudioSubWorkflowAssembler.OrderedChild> ordered(
            String id, ComponentExecutable exec, List<Object> rest) {
        List<StudioSubWorkflowAssembler.OrderedChild> out = new ArrayList<>();
        out.add(new StudioSubWorkflowAssembler.OrderedChild(id, exec));
        List<Object> pairs = rest == null ? List.of() : rest;
        for (int i = 0; i + 1 < pairs.size(); i += 2) {
            Object maybeExec = pairs.get(i + 1);
            if (!(maybeExec instanceof ComponentExecutable childExec)) {
                throw new IllegalArgumentException("expected ComponentExecutable at pair index " + i);
            }
            out.add(new StudioSubWorkflowAssembler.OrderedChild(
                    String.valueOf(pairs.get(i)), childExec));
        }
        return out;
    }

    /**
     * Build loop node from legacy {@code loopBody} map list (test-only; production uses explicit {@code Flow*Node}).
     *
     * @param nodeId nodeId
     * @param configs configs
     * @param ctx ctx
     * @return result
     */
    @SuppressWarnings("unchecked")
    public static FlowLoopNode loopNodeWithLegacyBody(
            String nodeId, Map<String, Object> configs, NodeBuildContext ctx) {
        Map<String, Object> cfg = new LinkedHashMap<>(configs == null ? Map.of() : configs);
        Object raw = cfg.remove("loopBody");
        List<StudioLoopGroupAssembler.OrderedLoopBodyChild> body = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> m)) {
                    continue;
                }
                String id = String.valueOf(m.get("id"));
                String type = String.valueOf(m.get("type"));
                Map<String, Object> nodeCfg = copyMap(m.get("configs"));
                body.add(
                        new StudioLoopGroupAssembler.OrderedLoopBodyChild(
                                id, new StudioLoopGroupAssembler.LoopBodyChild(legacyFlow(id, type, nodeCfg, ctx))));
            }
        }
        return loopNode(nodeId, cfg, body, ctx);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> copyMap(Object raw) {
        if (!(raw instanceof Map<?, ?> m)) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    private static ComponentExecutable legacyFlow(
            String nodeId, String irType, Map<String, Object> configs, NodeBuildContext ctx) {
        return switch (irType) {
            case "jiuwen.start" -> FlowStartNode.fromConfigs(nodeId, configs);
            case "jiuwen.end" -> FlowEndNode.fromConfigs(nodeId, configs);
            case "jiuwen.message" -> FlowMessageNode.fromConfigs(nodeId, configs);
            case "jiuwen.setVariable" ->
                    FlowSetVariableNode.fromConfigs(nodeId, configs, ctx.variableScope(), ctx.workflowId());
            case "jiuwen.exception" -> FlowExceptionNode.fromConfigs(nodeId, configs);
            case "jiuwen.input" -> FlowInputNode.fromConfigs(nodeId, configs);
            case "jiuwen.questioner" -> FlowQuestionerNode.fromConfigs(nodeId, configs);
            case "jiuwen.code" ->
                    new FlowCodeNode(
                            nodeId, configs, ctx.properties(), ctx.pythonExecutor(), ctx.tenantId(), ctx.workflowId());
            case "jiuwen.plugin", "jiuwen.flowApi" -> FlowPluginNode.fromConfigs(nodeId, configs, ctx.toolRegistry());
            case "jiuwen.LLMComponent", "jiuwen.llm" ->
                    new FlowLlmNode(
                            nodeId,
                            configs,
                            ctx.testOverrides() != null ? ctx.testOverrides().llmBridge() : null);
            case "jiuwen.agent", "jiuwen.flowAgent" ->
                    FlowAgentNode.fromConfigs(nodeId, configs, ctx.toolRegistry());
            default -> throw new IllegalArgumentException("unsupported loop body type: " + irType);
        };
    }
}

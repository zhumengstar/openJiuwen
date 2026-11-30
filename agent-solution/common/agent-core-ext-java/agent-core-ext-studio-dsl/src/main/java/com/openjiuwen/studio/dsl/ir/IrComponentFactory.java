/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.core.workflow.components.flow.SubWorkflowComponent;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.adapter.control.StudioLoopGroupAssembler;
import com.openjiuwen.studio.dsl.contract.ToolRegistry;
import com.openjiuwen.studio.dsl.exec.WorkflowVariableScope;
import com.openjiuwen.studio.dsl.llmchain.LlmChainEngine;
import com.openjiuwen.studio.dsl.nodes.FlowAgentNode;
import com.openjiuwen.studio.dsl.nodes.FlowAggregateNode;
import com.openjiuwen.studio.dsl.nodes.FlowBranchNode;
import com.openjiuwen.studio.dsl.nodes.FlowCardNode;
import com.openjiuwen.studio.dsl.nodes.FlowCodeNode;
import com.openjiuwen.studio.dsl.nodes.FlowComplexIntentDetectionNode;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowExceptionNode;
import com.openjiuwen.studio.dsl.nodes.FlowExtractorNode;
import com.openjiuwen.studio.dsl.nodes.FlowInputNode;
import com.openjiuwen.studio.dsl.nodes.FlowIntentDetectionNode;
import com.openjiuwen.studio.dsl.nodes.FlowKnowledgeRetrievalNode;
import com.openjiuwen.studio.dsl.nodes.FlowLlmNode;
import com.openjiuwen.studio.dsl.nodes.FlowLoopNode;
import com.openjiuwen.studio.dsl.nodes.FlowMcpNode;
import com.openjiuwen.studio.dsl.nodes.FlowMessageNode;
import com.openjiuwen.studio.dsl.nodes.FlowParamOutputNode;
import com.openjiuwen.studio.dsl.nodes.FlowPluginNode;
import com.openjiuwen.studio.dsl.nodes.FlowQaNode;
import com.openjiuwen.studio.dsl.nodes.FlowQuestionerNode;
import com.openjiuwen.studio.dsl.nodes.FlowSetVariableNode;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;
import com.openjiuwen.studio.dsl.nodes.FlowStreamTransformNode;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Maps IR {@code type} strings to Studio {@code Flow*} / core components — aligns with Python
 * {@code IRConverter._create_component} / {@code _add_component} dispatch.
 *
 * @since 0.1.1
 */
public final class IrComponentFactory {
    /**
     * Creates a new IrComponentFactory instance.
     */
    private IrComponentFactory() {
        throw new AssertionError("no IrComponentFactory instances");
    }

    /**
     * create simple.
     *
     * @param nodeId String value
     * @param type String value
     * @param configs {@code Map<String, Object>} value
     * @param ctx IrAssembleContext value
     * @return WorkflowComponent result
     */
    public static WorkflowComponent createSimple(
            String nodeId,
            String type,
            Map<String, Object> configs,
            IrAssembleContext ctx) {
        return createSimple(nodeId, type, configs, IrNodeDeclarations.none(), ctx);
    }

    /**
     * create simple with the node-level IR declarations beside {@code configs} (Python
     * {@code IRConverter._create_component(node, ...)} reads {@code node.get("inputs")} /
     * {@code node.get("outputs")} directly).
     *
     * @param nodeId String value
     * @param type String value
     * @param configs {@code Map<String, Object>} value
     * @param decl node-level declarations (nullable → none)
     * @param ctx IrAssembleContext value
     * @return WorkflowComponent result
     */
    public static WorkflowComponent createSimple(
            String nodeId,
            String type,
            Map<String, Object> configs,
            IrNodeDeclarations decl,
            IrAssembleContext ctx) {
        String t = normalizeType(type);
        Map<String, Object> cfg = configs == null ? Map.of() : configs;
        IrNodeDeclarations declarations = decl == null ? IrNodeDeclarations.none() : decl;
        ToolRegistry tools = ctx.toolRegistry();
        WorkflowVariableScope scope = ctx.variableScope();
        String workflowId = ctx.workflowId();

        WorkflowComponent component = switch (t) {
            case "jiuwen.start" -> FlowStartNode.fromConfigs(nodeId, cfg);
            case "jiuwen.end" -> FlowEndNode.fromConfigs(nodeId, cfg);
            case "jiuwen.llm", "jiuwen.llm_chain", "jiuwen.llmchain", "jiuwen.llmcomponent" ->
                    createLlm(nodeId, cfg, ctx);
            case "jiuwen.branch" -> FlowBranchNode.fromConfigs(nodeId, cfg);
            case "jiuwen.code" -> FlowCodeNode.fromConfigs(nodeId, cfg);
            case "jiuwen.message" -> FlowMessageNode.fromConfigs(nodeId, cfg);
            case "jiuwen.plugin", "jiuwen.api", "jiuwen.flowapi" ->
                    FlowPluginNode.fromConfigs(nodeId, cfg, tools);
            case "jiuwen.intentdetection" -> FlowIntentDetectionNode.fromConfigs(nodeId, cfg, tools);
            case "jiuwen.knowledgeretrieval" -> new FlowKnowledgeRetrievalNode(nodeId, cfg);
            case "jiuwen.questioner" -> FlowQuestionerNode.fromConfigs(nodeId, cfg);
            case "jiuwen.card", "jiuwen.flowcard" -> FlowCardNode.fromConfigs(nodeId, cfg);
            case "jiuwen.input", "jiuwen.flowinput" -> FlowInputNode.fromConfigs(nodeId, cfg);
            case "jiuwen.setvariable" -> FlowSetVariableNode.fromConfigs(nodeId, cfg, scope, workflowId);
            case "jiuwen.aggregate", "jiuwen.aggregation", "jiuwen.flowaggregate" ->
                    FlowAggregateNode.fromConfigs(nodeId, cfg);
            case "jiuwen.exception" -> FlowExceptionNode.fromConfigs(nodeId, cfg);
            case "jiuwen.extractor", "jiuwen.infoextraction" -> FlowExtractorNode.fromConfigs(nodeId, cfg);
            case "jiuwen.mcp", "jiuwen.flowmcp" -> FlowMcpNode.fromConfigs(nodeId, cfg);
            case "jiuwen.agent", "jiuwen.flowagent", "jiuwen.llmreact" ->
                    FlowAgentNode.fromConfigs(nodeId, cfg, tools);
            case "jiuwen.streamtransform" -> FlowStreamTransformNode.fromConfigs(nodeId, cfg);
            case "ei.qa" -> FlowQaNode.fromConfigs(nodeId, cfg, declarations.inputs());
            case "ei.paramoutput" -> FlowParamOutputNode.fromConfigs(nodeId, cfg);
            case "ei.complexintentdetection" -> new FlowComplexIntentDetectionNode(
                    nodeId, cfg, ctx.subWorkflowResolver(), ctx.buildContext(), tools, null);
            default -> throw new IrAssembleException(
                    "IR_COMPONENT_UNKNOWN",
                    "unsupported workflow component type for openjiuwen workflow: " + type);
        };
        if (component instanceof AbstractStudioNode studio) {
            studio.bindNodeOutputs(declarations.outputs());
        }
        return component;
    }

    /**
     * LLM node. A test model bridge on the assemble context is used when present;
     * production contexts have no overrides and keep the default client.
     *
     * @param nodeId node id
     * @param configs IR configs
     * @param ctx assemble context
     * @return llm component
     */
    private static FlowLlmNode createLlm(
            String nodeId, Map<String, Object> configs, IrAssembleContext ctx) {
        Optional<LlmChainEngine.ModelBridge> bridge = testLlmBridge(ctx);
        if (bridge.isEmpty()) {
            return FlowLlmNode.fromConfigs(nodeId, configs);
        }
        return new FlowLlmNode(nodeId, configs, bridge.get());
    }

    /**
     * Test-only model bridge carried by the assemble context.
     *
     * @param ctx assemble context
     * @return bridge when a test override is present
     */
    private static Optional<LlmChainEngine.ModelBridge> testLlmBridge(IrAssembleContext ctx) {
        if (ctx == null || ctx.buildContext() == null || ctx.buildContext().testOverrides() == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(ctx.buildContext().testOverrides().llmBridge());
    }

    /**
     * create loop.
     *
     * @param nodeId String value
     * @param configs {@code Map<String, Object>} value
     * @param body {@code List<StudioLoopGroupAssembler.OrderedLoopBodyChild>} value
     * @param ctx IrAssembleContext value
     * @return FlowLoopNode result
     */
    public static FlowLoopNode createLoop(
            String nodeId,
            Map<String, Object> configs,
            List<StudioLoopGroupAssembler.OrderedLoopBodyChild> body,
            IrAssembleContext ctx) {
        return createLoop(nodeId, configs, body, ctx, null);
    }

    /**
     * create loop with the node-level {@code outputs} declaration (Python
     * {@code IRConverter}: {@code output_schema = _convert_schema(node.get("outputs"))}).
     *
     * @param nodeId String value
     * @param configs {@code Map<String, Object>} value
     * @param body {@code List<StudioLoopGroupAssembler.OrderedLoopBodyChild>} value
     * @param ctx IrAssembleContext value
     * @param declaredOutputs node-level {@code outputs} declaration (nullable)
     * @return FlowLoopNode result
     */
    public static FlowLoopNode createLoop(
            String nodeId,
            Map<String, Object> configs,
            List<StudioLoopGroupAssembler.OrderedLoopBodyChild> body,
            IrAssembleContext ctx,
            Object declaredOutputs) {
        AtomicReference<Map<String, Object>> frame = new AtomicReference<>();
        StudioLoopGroupAssembler.AssembledLoop assembled =
                StudioLoopGroupAssembler.assemble(
                        nodeId,
                        configs,
                        body,
                        new StudioLoopGroupAssembler.LoopAssemblyInputs(
                                ctx.buildContext(), frame, declaredOutputs));
        return new FlowLoopNode(nodeId, configs, assembled, ctx.buildContext());
    }

    /**
     * create sub workflow.
     *
     * @param child com.openjiuwen.core.workflow.Workflow value
     * @return SubWorkflowComponent result
     */
    public static SubWorkflowComponent createSubWorkflow(com.openjiuwen.core.workflow.Workflow child) {
        return new SubWorkflowComponent(child);
    }

    /**
     * Returns whether loop.
     *
     * @param type String value
     * @return boolean result
     */
    public static boolean isLoop(String type) {
        return "jiuwen.loop".equals(normalizeType(type));
    }

    /**
     * Returns whether sub workflow.
     *
     * @param type String value
     * @return boolean result
     */
    public static boolean isSubWorkflow(String type) {
        String t = normalizeType(type);
        return "jiuwen.subworkflow".equals(t) || "jiuwen.workflowcomposite".equals(t);
    }

    /**
     * Returns whether start.
     *
     * @param type String value
     * @return boolean result
     */
    public static boolean isStart(String type) {
        return "jiuwen.start".equals(normalizeType(type));
    }

    /**
     * Returns whether end.
     *
     * @param type String value
     * @return boolean result
     */
    public static boolean isEnd(String type) {
        return "jiuwen.end".equals(normalizeType(type));
    }

    /**
     * Returns whether Agent / LLMReAct / FlowAgent.
     *
     * @param type IR type
     * @return true when the type assembles to {@code FlowAgentNode}
     */
    public static boolean isAgent(String type) {
        String t = normalizeType(type);
        return "jiuwen.agent".equals(t) || "jiuwen.flowagent".equals(t) || "jiuwen.llmreact".equals(t);
    }

    /**
     * Returns whether stream transform.
     *
     * @param type String value
     * @return boolean result
     */
    public static boolean isStreamTransform(String type) {
        return "jiuwen.streamtransform".equals(normalizeType(type));
    }

    /**
     * Record the canonical IR node type on a streamTransform node's configs — Python
     * {@code IRConverter._create_component} builds {@code WorkflowMetadata(node_type=node["type"])}
     * for {@code jiuwen.streamTransform}, so its stream frames always report the IR type instead of
     * the Studio display name. Java nodes are built from configs alone, so the assembler (and the
     * fidelity expectation built from the same IR) injects it here.
     *
     * @param type IR node type
     * @param mutableConfigs configs copy handed to the component (mutated in place)
     */
    public static void injectStreamTransformNodeType(String type, Map<String, Object> mutableConfigs) {
        if (mutableConfigs != null && isStreamTransform(type)) {
            mutableConfigs.put("node_type", FlowStreamTransformNode.IR_TYPE);
        }
    }

    /**
     * Returns whether LLM / LLMChain component types (Python {@code jiuwen.llm*}).
     *
     * @param type IR type
     * @return true when the type assembles to {@code FlowLlmNode}
     */
    public static boolean isLlm(String type) {
        String t = normalizeType(type);
        return "jiuwen.llm".equals(t)
                || "jiuwen.llm_chain".equals(t)
                || "jiuwen.llmchain".equals(t)
                || "jiuwen.llmcomponent".equals(t);
    }

    /**
     * Returns whether supported type.
     *
     * @param type String value
     * @return boolean result
     */
    public static boolean isSupportedType(String type) {
        String t = normalizeType(type);
        if (t.isEmpty()) {
            return false;
        }
        if (isLoop(t) || isSubWorkflow(t) || isStart(t) || isEnd(t)) {
            return true;
        }
        return switch (t) {
            case "jiuwen.llm",
                    "jiuwen.llm_chain",
                    "jiuwen.llmchain",
                    "jiuwen.llmcomponent",
                    "jiuwen.branch",
                    "jiuwen.code",
                    "jiuwen.message",
                    "jiuwen.plugin",
                    "jiuwen.api",
                    "jiuwen.flowapi",
                    "jiuwen.intentdetection",
                    "jiuwen.knowledgeretrieval",
                    "jiuwen.questioner",
                    "jiuwen.card",
                    "jiuwen.flowcard",
                    "jiuwen.input",
                    "jiuwen.flowinput",
                    "jiuwen.setvariable",
                    "jiuwen.aggregate",
                    "jiuwen.aggregation",
                    "jiuwen.flowaggregate",
                    "jiuwen.exception",
                    "jiuwen.extractor",
                    "jiuwen.infoextraction",
                    "jiuwen.mcp",
                    "jiuwen.flowmcp",
                    "jiuwen.agent",
                    "jiuwen.flowagent",
                    "jiuwen.llmreact",
                    "jiuwen.streamtransform",
                    "ei.qa",
                    "ei.paramoutput",
                    "ei.complexintentdetection" -> true;
            default -> false;
        };
    }

    /**
     * normalize type.
     *
     * @param type String value
     * @return String result
     */
    static String normalizeType(String type) {
        if (type == null) {
            return "";
        }
        return type.trim().toLowerCase(Locale.ROOT);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.controllerir;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.studio.dsl.controller.ControllerAgent;
import com.openjiuwen.studio.dsl.controller.member.ControllerMemberAgent;
import com.openjiuwen.studio.dsl.controller.workflow.WorkflowGraphControllerWorkflowExecutor;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;
import com.openjiuwen.studio.dsl.ir.IrWorkflowGraphAssembler;
import com.openjiuwen.studio.dsl.ir.StudioIrSdk;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrAssembleContext;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrAssembleResult;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrAssembleException;
import com.openjiuwen.studio.dsl.multiagent.HierarchicalAgentGroup;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

/**
 * 控制器 IR 装配 + 组工厂（FEAT-031 §7 能力展示）：从离线 bundle 装配 {@code AgentGroupConfig}，
 * 补上成员 factory（运行时桥必需），再构建 {@link HierarchicalAgentGroup}。
 *
 * <p>装配链路（SDK 承担，demo 零装配逻辑）：{@code BundleControllerIrSource(bundleDir)} →
 * {@code StudioIrSdk.loadAgentGroupFromBundleResult(bundleDir, ROOT_AGENT_ID, ctx, hostOverlay)}
 * （bundle 映射 merge 环境 overlay）→ {@code withMemberFactory} 注入 controller 成员 →
 * 组构建。失败在装配期抛出 {@link ControllerIrAssembleException}（含引用路径）。</p>
 *
 * <p>执行链路（图执行）：controller 成员执行器 = {@link WorkflowGraphControllerWorkflowExecutor}
 * （IR 图装配委托 {@link IrWorkflowGraphAssembler}，§4 装配器承担全部 IR → 可执行对象转换；
 * session 每请求注入，图执行下模型走 session model_map）。</p>
 *
 * <p>LLM 契约（demo 决定）：必须配置 {@code LLM_API_KEY}，否则 {@link #requireLlm()} 启动即失败
 * （IR workflow 是固定 LLM 节点 + bundle 模型映射空 endpoint/apiKey，§7 装配校验 requireResolved
 * 本身就会硬失败；这里提前给出可读报错）。</p>
 *
 * @since 0.1.2
 */
public final class ControllerIrGroupFactory {
    /** bundle 主控制器 agentId（= 组 groupId）。 */
    public static final String ROOT_AGENT_ID = "71abe847-30b8-4bd2-a150-b52c006e93f9";

    /** optional root agent override for controlled bundles. */
    public static final String ENV_ROOT_AGENT_ID = "CONTROLLER_IR_ROOT_AGENT_ID";

    /** system-property alternative for {@link #ENV_ROOT_AGENT_ID}. */
    public static final String PROPERTY_ROOT_AGENT_ID = "controller.ir.root-agent-id";

    private static final Logger LOG = Logger.getLogger(ControllerIrGroupFactory.class.getName());

    private ControllerIrGroupFactory() {
    }

    /**
     * 无 {@code LLM_API_KEY} 启动即失败（demo 契约：IR 工作流必须真实 LLM，无降级模式）。
     *
     * @throws IllegalStateException 未配置 {@code LLM_API_KEY} 时抛出（含配置指引）
     */
    public static void requireLlm() {
        if (!LlmSupport.hasLlm()) {
            throw new IllegalStateException(
                    "controller-ir demo 需要真实 LLM：请设置环境变量 " + LlmSupport.ENV_LLM_API
                            + "（可选 " + LlmSupport.ENV_API_BASE + "/" + LlmSupport.ENV_MODEL_NAME
                            + "），密钥绝不进代码/yml（参考 demo/.env，已被 .gitignore 忽略）。"
                            + "IR workflow 是固定 LLM 节点，无降级模式。");
        }
    }

    /**
     * 装配（环境 overlay）：SDK bundle+overlay 入口。
     *
     * @return 装配结果（rootAgentId / agentCount / referencePaths / groupConfig）
     */
    public static ControllerIrAssembleResult assemble() {
        requireLlm();
        return assemble(BundleResources.bundleDir(), envOverlay());
    }

    /**
     * 装配（显式 overlay，测试用）。
     *
     * @param hostOverlay 显式模型映射 overlay
     * @return 装配结果
     */
    public static ControllerIrAssembleResult assemble(IrModelMapping hostOverlay) {
        return assemble(BundleResources.bundleDir(), hostOverlay);
    }

    /**
     * 装配（指定 bundle 目录 + 显式 overlay，测试用）：SDK 内部做 bundle 映射 merge(overlay)。
     *
     * @param bundleDir   bundle 目录（含 manifest.json / model-mapping.json）
     * @param hostOverlay 显式模型映射 overlay
     * @return 装配结果
     */
    public static ControllerIrAssembleResult assemble(Path bundleDir, IrModelMapping hostOverlay) {
        ControllerIrAssembleResult result = StudioIrSdk.loadAgentGroupFromBundleResult(
                bundleDir, rootAgentId(), ControllerIrAssembleContext.builder().build(), hostOverlay);
        LOG.info(() -> "controller IR 装配完成: root=" + result.rootAgentId()
                + ", agents=" + result.agentCount()
                + ", referencePaths=" + result.referencePaths());
        return result;
    }

    /**
     * Root controller agent id; the built-in bundle uses {@link #ROOT_AGENT_ID} by default.
     *
     * @return configured root agent id
     */
    public static String rootAgentId() {
        String override = System.getenv(ENV_ROOT_AGENT_ID);
        if (override == null || override.isBlank()) {
            override = System.getProperty(PROPERTY_ROOT_AGENT_ID);
        }
        return override == null || override.isBlank() ? ROOT_AGENT_ID : override.strip();
    }

    /**
     * 运行时桥用的合并模型映射（bundle + 环境 overlay）——与 {@link #assemble()} 同源。
     *
     * @return 合并后的模型映射
     */
    public static IrModelMapping hostModelMapping() {
        return bundleMapping(BundleResources.bundleDir())
                .merge(envOverlay() == null ? IrModelMapping.empty() : envOverlay());
    }

    /**
     * 构建组（每次请求重建组实例，session 每请求注入）：装配结果 → {@code withMemberFactory}
     * 注入 controller 成员（图执行器 = {@link IrWorkflowGraphAssembler} + {@link
     * WorkflowGraphControllerWorkflowExecutor}）→ 组构建。
     *
     * @param result       装配结果
     * @param modelMapping 合并模型映射（bundle + 环境 overlay）
     * @param session      本次请求的 Agent session（图执行时经它创建 workflow session）
     * @return 未启动的 {@link HierarchicalAgentGroup}
     */
    public static HierarchicalAgentGroup newGroup(
            ControllerIrAssembleResult result, IrModelMapping modelMapping, AgentSessionApi session) {
        IrModelMapping mapping = modelMapping == null ? IrModelMapping.empty() : modelMapping;
        // result.childIrLoader()：bundle manifest 派生的子流解析能力（issue #440 E17）
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                new IrWorkflowGraphAssembler(mapping, result.childIrLoader()), session);
        return new HierarchicalAgentGroup(result.withMemberFactory(cfg -> new ControllerMemberAgent(
                new ControllerAgent(cfg.getControllerConfig(), executor, LlmSupport.intentInvoker())))
                .groupConfig());
    }

    /**
     * 环境 overlay：bundle 模型 id 集合 → 环境 endpoint/apiKey。
     *
     * @return 环境模型映射 overlay（无 bundle 模型 id 时为空映射）
     */
    private static IrModelMapping envOverlay() {
        return LlmSupport.modelOverlay(bundleMapping(BundleResources.bundleDir()).models().keySet());
    }

    private static IrModelMapping bundleMapping(Path bundleDir) {
        Path mapping = bundleDir.resolve("model-mapping.json");
        if (!Files.isRegularFile(mapping)) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_IR_INVALID,
                    "bundle 缺 model-mapping.json: " + bundleDir);
        }
        return IrModelMapping.fromJsonFile(mapping);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.workflow.GraphWorkflowAssembler;

import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * IR 默认图装配实现（FEAT-031 §4.1）：{@code WorkflowContext.workflowIr} → §4
 * {@link IrWorkflowAssembler} 装配（loop 折叠 / 分支意图路由 / 并行 / 子工作流全部由
 * §4 装配器承担，本类零装配逻辑）。构造注入合并后的模型映射（bundle + host overlay，
 * §7 挂载校验 {@code requireResolved} 用）。
 *
 * <p>{@code childIrLoader}（可选）：bundle 模式装配结果
 * （{@code ControllerIrAssembleResult.childIrLoader()}）派生自 manifest 的
 * {@code irPathToLocal}，携带后 {@code workflowComposite} 子流节点才可解析；为 null 时
 * 子流节点走 {@code SkippedSubWorkflowComponent}（装配期 WARN、调用期
 * {@code IR_SUBWORKFLOW_MISSING}）。</p>
 *
 * @since 0.1.2
 */
public final class IrWorkflowGraphAssembler implements GraphWorkflowAssembler {
    private final IrModelMapping modelMapping;
    private final Function<String, Map<String, Object>> childIrLoader;

    /**
     * Create the IR graph assembler.
     *
     * @param modelMapping merged model mapping (bundle + host overlay), may be empty
     * @since 0.1.2
     */
    public IrWorkflowGraphAssembler(IrModelMapping modelMapping) {
        this(modelMapping, null);
    }

    /**
     * Create the IR graph assembler with sub-workflow resolution.
     *
     * @param modelMapping merged model mapping (bundle + host overlay), may be empty
     * @param childIrLoader 子流 IR 解析函数（bundle 装配结果携带）；null 时子流节点装配期 skip
     * @since 0.1.2
     */
    public IrWorkflowGraphAssembler(
            IrModelMapping modelMapping, Function<String, Map<String, Object>> childIrLoader) {
        this.modelMapping = modelMapping == null ? IrModelMapping.empty() : modelMapping;
        this.childIrLoader = childIrLoader;
    }

    /**
     * Assemble the executable workflow graph from the context IR.
     *
     * <p>取舍（2026-09-21 实测）：空 IR（未知 workflowId，{@code workflowIr} 为 null /
     * 缺 components）由 §4 {@link IrSchemaValidator} 以 {@link IrAssembleException}
     * （IR_REQUIRED_FIELD）直接拒绝 —— 本装配器不合成空图；空 answer 兜底由执行器
     * 空 answer 路径承担（宿主按需选择是否捕获装配期异常走该路径）。</p>
     *
     * @param context workflow context of the current run
     * @return the executable graph, never null
     * @throws IrAssembleException when the IR is empty/invalid or a model mapping is unresolved
     * @since 0.1.2
     */
    @Override
    public Workflow assemble(WorkflowContext context) {
        Objects.requireNonNull(context, "context");
        Map<String, Object> ir = context.getWorkflowIr();
        IrAssembleContext.Builder builder = IrAssembleContext.builder()
                .workflowId(context.getWorkflowId())
                .modelMapping(modelMapping);
        // 挂载期注入的子流 IR 加载器（ControllerConfig → WorkflowContext）：controller 挂载路径
        // 与 §4 bundle 路径（StudioIrSdk.loadWorkflowFromBundle）同语义——缺子流 WARN + skip，
        // 不 fail 父装配；未注入（null）时保持原行为（子流节点退化为 skip 占位）。
        // 构造注入（bundle 装配结果携带）作为兜底（ControllerIrGroupFactory 路径）。
        Function<String, Map<String, Object>> loader = context.getChildIrLoader() != null
                ? context.getChildIrLoader()
                : childIrLoader;
        if (loader != null) {
            builder.childIrLoader(loader);
        }
        IrAssembleContext ctx = builder.build();
        // §7 强校验：装配期失败带 workflowId 上下文（不裸透到执行期）
        IrWorkflowAssembler.validate(ir, ctx);
        return IrWorkflowAssembler.assemble(ir, ctx);
    }
}

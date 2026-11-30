/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.config.GroupSettings;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * 控制器 IR 装配结果（§7 §2.2 出参表）；referencePaths 按装配顺序记录，用于诊断。
 *
 * <p>{@code childIrLoader}：bundle 模式下由装配期 irSource 派生的子工作流 IR 解析函数
 * （§4 {@code IrAssembleContext.childIrLoader} 语义）。运行时图装配器
 * （{@code IrWorkflowGraphAssembler}）须携带它，否则 {@code workflowComposite} 子流节点
 * 在装配期被 skip、调用期抛 {@code IR_SUBWORKFLOW_MISSING}。可为 null（源不支持子流解析）。</p>
 *
 * @since 0.1.2
 */
public record ControllerIrAssembleResult(
        AgentGroupConfig groupConfig,
        String rootAgentId,
        int agentCount,
        List<String> referencePaths,
        Function<String, Map<String, Object>> childIrLoader) {

    /**
     * 装配结果级成员 factory 注入：SDK 内部复制 {@link AgentConfig}（id/taskId/irPath/
     * published/controllerConfig/agentRuntimeConfig/extraFields 逐项搬移），把 factory
     * 挂到主成员与全部成员上。原装配结果不变 —— 同一结果可重复构建组。
     *
     * @param factory 成员工厂（demo 用它注入 controller 成员；每次实例化都新建
     *                {@code ControllerMemberAgent}，避免请求间状态泄漏）
     * @return 带 factory 的新装配结果
     * @since 0.1.2
     */
    public ControllerIrAssembleResult withMemberFactory(Function<AgentConfig, MemberAgent> factory) {
        Objects.requireNonNull(factory, "factory");
        AgentGroupConfig src = groupConfig;
        if (src.getMainAgent() == null) {
            // 无主成员组（公开 builder 的 build() 强约束 mainAgent 非空，此路径不可达）：
            // 无注入目标，原样携带原 groupConfig，仍返回新结果 —— 调用方不受原结果污染影响。
            return new ControllerIrAssembleResult(src, rootAgentId, agentCount, referencePaths, childIrLoader);
        }
        AgentConfig main = rebuild(src.getMainAgent(), factory);
        List<AgentConfig> agents = src.getAgents() == null ? null
                : src.getAgents().stream().map(agent -> rebuild(agent, factory)).toList();
        AgentGroupConfig rebuilt = AgentGroupConfig.builder()
                .groupId(src.getGroupId())
                .groupName(src.getGroupName())
                .description(src.getDescription())
                .mainAgent(main)
                .agents(agents)
                .groupSettings(src.getGroupSettings() == null ? GroupSettings.defaults() : src.getGroupSettings())
                .maxAgentCalls(src.getMaxAgentCalls())
                .build();
        return new ControllerIrAssembleResult(rebuilt, rootAgentId, agentCount, referencePaths, childIrLoader);
    }

    private static AgentConfig rebuild(AgentConfig src, Function<AgentConfig, MemberAgent> factory) {
        return AgentConfig.builder()
                .id(src.getId())
                .taskId(src.getTaskId())
                .irPath(src.getIrPath())
                .published(src.isPublished())
                .controllerConfig(src.getControllerConfig())
                .agentRuntimeConfig(src.getAgentRuntimeConfig())
                .extraFields(src.getExtraFields())
                .factory(factory)
                .build();
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.component.Start;
import com.openjiuwen.core.workflow.component.End;
import com.openjiuwen.core.workflow.component.tool.ToolComponent;
import com.openjiuwen.core.workflow.component.tool.ToolComponentConfig;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 蓝图→core WorkflowAgent 编译器——HITL / 结构化输出场景的第二执行后端（R9 GEPA 帕累托 D）。
 *
 * <p><b>设计</b>：蓝图是中立 IR，本编译器把 pipeline / single 型蓝图编译到
 * core WorkflowAgent 组件图——每步一个 ToolComponent（成员 SubAgentExecutor 包装为
 * LocalFunction），串行连线 + Start/End 收口。场景需要 HITL（QuestionerComponent）
 * 或结构化输出（LLMComponent.setOutputConfig）时，消费方在编译产物上追加组件。</p>
 *
 * <p><b>限制（诚实声明）</b>：core WorkflowAgent <b>无并行执行</b>（jar 实核组件清单，
 * R9 发现）——dag/parallel/cross_validation 型蓝图被本后端<b>直接拒绝</b>
 * （抛异常并指引回调度器），不会静默压扁为串行。
 * 并行场景请用 {@link BlueprintScheduler}（第一执行后端）。</p>
 *
 * <p>规约合规：纯 Java 语义层（无 Spring）；final 类 + 静态 build 工厂（§1）；
 * SETools G.NAM/G.CMT/G.TYP 全过。</p>
 *
 * @since 2026-10
 */
public final class BlueprintWorkflowCompiler {
    private BlueprintWorkflowCompiler() {
    }

    /**
     * 编译 pipeline / single 型蓝图到 core Workflow。
     *
     * @param spec 图纸规格（仅支持 PIPELINE / SINGLE——其它型抛异常并指引用调度器后端）
     * @param bindings 成员绑定（memberId → 执行体）
     * @return 可执行的 core Workflow
     * @throws IllegalArgumentException 图纸型不适用本后端 / 绑定缺口
     */
    public static Workflow compile(final BlueprintSpec spec,
            final Map<String, SubAgentExecutor> bindings) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(bindings, "bindings");
        if (spec.type() != BlueprintType.PIPELINE && spec.type() != BlueprintType.SINGLE) {
            throw new IllegalArgumentException("blueprint id=" + spec.id() + " type=" + spec.type()
                    + " not supported by WorkflowAgent backend (no parallel); use BlueprintScheduler");
        }
        for (MemberSpec member : spec.members()) {
            if (!bindings.containsKey(member.id())) {
                throw new IllegalArgumentException("missing binding for member=" + member.id());
            }
        }

        Workflow wf = new Workflow(WorkflowCard.builder()
                .id(spec.id()).name(spec.id()).version("1.0")
                .description("compiled from blueprint: " + spec.id()).build());

        // Start：把用户输入引入图内
        wf.setStartComp("start", new Start(), Map.of("query", "${query}"), null);

        // 每步一个 ToolComponent（成员执行体包装为 LocalFunction）
        String prevNodeId = "start";
        Map<String, String> stepOutputs = new LinkedHashMap<>();
        for (int i = 0; i < spec.steps().size(); i++) {
            StepSpec step = spec.steps().get(i);
            String nodeId = step.id();
            MemberSpec member = memberOf(spec, step.member());

            boolean firstStep = "start".equals(prevNodeId);
            LocalFunction tool = memberAsTool(member, bindings.get(step.member()), firstStep);
            wf.addWorkflowComp(nodeId,
                    new ToolComponent(new ToolComponentConfig()).bindTool(tool),
                    firstStep ? Map.of("query", "${start.query}")
                            : Map.of("query", "${" + prevNodeId + ".data.result}",
                                    "userInput", "${start.query}"),
                    null);
            wf.addConnection(prevNodeId, nodeId);
            stepOutputs.put(nodeId, "${" + nodeId + ".data.result}");
            prevNodeId = nodeId;
        }

        // End：收集全部步骤产物
        Map<String, Object> endMapping = new HashMap<>();
        stepOutputs.forEach((stepId, ref) -> endMapping.put(stepId, ref));
        wf.setEndComp("end", new End(), endMapping, null);
        if (!"start".equals(prevNodeId)) {
            wf.addConnection(prevNodeId, "end");
        }
        return wf;
    }

    /**
     * 把成员执行体包装为 LocalFunction（ToolComponent 的绑定面）。
     *
     * @param member 成员声明
     * @param executor 执行体
     * @param firstStep 是否首步（首步 query 为原始用户输入）
     * @return LocalFunction 工具
     */
    // 成员函数返回 Map（图引擎组件内部格式），非 ToolOutput
    // （那是模型直接调用工具的信封）——不同层不同契约
    static LocalFunction memberAsTool(final MemberSpec member, final SubAgentExecutor executor,
            final boolean firstStep) {
        ToolCard card = ToolCard.builder()
                .id(member.id()).name(member.id())
                .description(member.instruction())
                .inputParams(Map.of("type", "object",
                        "properties", Map.of("query",
                                        Map.of("type", "string", "description", "Task input"),
                                "userInput",
                                        Map.of("type", "string", "description", "Original user input")),
                        "required", List.of("query")))
                .build();
        return new LocalFunction(card, inputs -> {
            Object query = inputs.get("query");
            String upstream = query == null ? "" : String.valueOf(query);
            Object original = inputs.get("userInput");
            String originalInput = original == null ? "" : String.valueOf(original);
            // 与调度器「每步收 userInput + 上游产物投影」口径对齐:首步 query 即原始
            // 用户输入,走 userInput 位;后续步 query 为上游产物、拼进 subGoal 的
            // [upstream outputs] 投影段,原始用户输入经 userInput 参数(图内接线
            // ${start.query})继续走 userInput 位——两个后端成员输入同构。
            String subGoal = firstStep || upstream.isBlank() ? member.instruction()
                    : member.instruction() + "\n\n[upstream outputs]\n" + upstream;
            String userInput = firstStep ? upstream : originalInput;
            String result = executor.execute(userInput, subGoal);
            return Map.of("result", result == null ? "" : result);
        });
    }

    private static MemberSpec memberOf(final BlueprintSpec spec, final String memberId) {
        for (MemberSpec member : spec.members()) {
            if (member.id().equals(memberId)) {
                return member;
            }
        }
        throw new IllegalArgumentException("member not found: " + memberId);
    }
}

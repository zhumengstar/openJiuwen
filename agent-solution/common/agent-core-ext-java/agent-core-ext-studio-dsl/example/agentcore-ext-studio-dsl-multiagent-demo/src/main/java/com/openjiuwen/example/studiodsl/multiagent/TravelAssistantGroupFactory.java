/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.multiagent;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.studio.dsl.controller.ControllerAgent;
import com.openjiuwen.studio.dsl.controller.config.AgentMetadata;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.GlobalIntentConfig;
import com.openjiuwen.studio.dsl.controller.config.WorkflowConfig;
import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.HandlerType;
import com.openjiuwen.studio.dsl.controller.member.ControllerMemberAgent;
import com.openjiuwen.studio.dsl.controller.workflow.WorkflowGraphControllerWorkflowExecutor;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionLlmDetector;
import com.openjiuwen.studio.dsl.multiagent.HierarchicalAgentGroup;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.config.GroupSettings;

import java.util.List;
import java.util.Map;

/**
 * Builds the travel-assistant {@link HierarchicalAgentGroup} (FEAT-031 §5) — the main member is
 * a {@link ControllerMemberAgent} (LLM intent recognition → local workflows / child-agent
 * handoff, with parameter questioning and interrupt/resume), plus two specialist child agents.
 *
 * <p>The IR → config assembly is deliberately out of this demo's scope — the controller slice
 * only accepts configs constructed via the Java API, so the factory wires the members directly
 * (authoritative pattern: {@code ControllerMemberAgentGroupIntegrationTest}).</p>
 *
 * <p>Category numbering (see {@link LlmSupport}): 分类1=意图不明 → 分类2=greeting (global
 * intent) → 分类3=wf-assist → 分类4=wf-hotel-booking → 分类5=flight-query → 分类6=trip-change.
 * Changing the assembly order below requires syncing the scripted classifier.</p>
 *
 * @since 0.1.1
 */
public final class TravelAssistantGroupFactory {
    /** stable group id exposed through the group card. */
    public static final String GROUP_ID = "studio-dsl-multiagent-demo";

    /** role prompt of the flight-query specialist (real-LLM mode). */
    public static final String FLIGHT_QUERY_ROLE =
            "你是机票查询子代理。根据用户需求提供航班时刻、机票价格、航班动态等信息。"
                    + "本 demo 使用模拟数据（示例：北京-上海 8:00 起，票价 ¥1200 起），请勿编造真实航班。"
                    + "请直接回答问题，保持简洁。";

    /** role prompt of the trip-change specialist (real-LLM mode). */
    public static final String TRIP_CHANGE_ROLE =
            "你是退改签子代理。根据用户需求办理机票退票、改签、行程变更。"
                    + "本 demo 使用模拟规则（示例：改签手续费 ¥200，退款到账约 3 个工作日），请勿编造真实规则。"
                    + "请直接回答问题，保持简洁。";

    private TravelAssistantGroupFactory() {
    }

    /**
     * Build a fresh group in real-LLM mode ({@code LLM_API_KEY} from the environment) or
     * degraded scripted mode when no key is set.
     *
     * @param session request session (graph executor is built per request from it), may be null
     * @return a new, not-yet-started hierarchical agent group
     * @since 0.1.2
     */
    public static HierarchicalAgentGroup newGroup(AgentSessionApi session) {
        return newGroup(LlmSupport.intentInvoker(), LlmSupport.hasLlm(), session);
    }

    /**
     * Build a fresh group with an explicit intent classifier and LLM-node flag (tests force the
     * scripted classifier here so group tests stay deterministic regardless of the environment).
     *
     * @param intentInvoker intent classifier for the controller agent
     * @param useLlmNodes   true → {@code FlowLlmNode} graphs, false → degraded message graphs
     * @param session       request session (graph executor is built per request from it), may be null
     * @return a new, not-yet-started hierarchical agent group
     * @since 0.1.2
     */
    public static HierarchicalAgentGroup newGroup(
            IntentDetectionLlmDetector.ModelInvoker intentInvoker, boolean useLlmNodes, AgentSessionApi session) {
        ControllerConfig config = controllerConfig();
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                TravelWorkflowGraphs.assembler(useLlmNodes), session);

        AgentConfig mainCfg = AgentConfig.builder()
                .id(TravelAgentIds.MAIN_ID)
                // 每次实例化成员都新建 ControllerMemberAgent（新 ContextManager）——运行时桥
                // 每次请求重建组，若复用同一 ControllerAgent 实例，上一次请求的 taskEnd/工作流
                // 状态会泄漏进本次，导致 planner 短路跳过意图识别
                .factory(cfg -> new ControllerMemberAgent(
                        new ControllerAgent(controllerConfig(), executor, intentInvoker)))
                .build();
        AgentConfig flightCfg = AgentConfig.builder()
                .id(TravelAgentIds.FLIGHT_QUERY_ID)
                .factory(cfg -> new TravelChildAgent(
                        TravelAgentIds.FLIGHT_QUERY_ID, FLIGHT_QUERY_ROLE,
                        List.of("退票", "改签", "取消行程", "退订")))
                .build();
        AgentConfig changeCfg = AgentConfig.builder()
                .id(TravelAgentIds.TRIP_CHANGE_ID)
                .factory(cfg -> new TravelChildAgent(
                        TravelAgentIds.TRIP_CHANGE_ID, TRIP_CHANGE_ROLE,
                        List.of("查询航班", "订票")))
                .build();

        AgentGroupConfig groupConfig = AgentGroupConfig.builder()
                .groupId(GROUP_ID)
                .groupName("travel-assistant")
                .description("差旅助手：主控制器 LLM 意图识别 → 机票查询/退改签子 Agent 转交 + 酒店预订工作流（含参数追问与中断恢复）")
                .mainAgent(mainCfg)
                .agents(List.of(mainCfg, flightCfg, changeCfg))
                .groupSettings(GroupSettings.defaults())
                .maxAgentCalls(6)
                .build();
        return new HierarchicalAgentGroup(groupConfig);
    }

    private static ControllerConfig controllerConfig() {
        ControllerConfig config = new ControllerConfig();
        config.setTaskId("travel-assistant-task");
        config.setMaxIterations(5);
        config.setUserPrompt("你是差旅助手主控制器，根据用户请求选择最合适的功能分类。");

        // 分类2：greeting → WORKFLOW 类型，handler 指向 wf-assist（TEXT 话术路径风险高，复用工作流）
        config.getGlobalIntents().add(new GlobalIntentConfig(
                "greeting", "greeting-1", "打招呼、自我介绍、询问能做什么",
                HandlerType.WORKFLOW, Map.of("name", TravelWorkflowGraphs.WF_ASSIST),
                false, ActionAfterCompletionType.CONTINUE));

        // 分类3：wf-assist（GENERAL workflow）
        WorkflowConfig assist = new WorkflowConfig();
        assist.setConfigName(TravelWorkflowGraphs.WF_ASSIST);
        assist.setWorkflowIr(Map.of(
                "workflowId", TravelWorkflowGraphs.WF_ASSIST,
                "workflowName", TravelWorkflowGraphs.WF_ASSIST,
                "description", "通用出行咨询与建议"));
        assist.setIntentName("通用咨询");
        assist.setActionAfterCompletion(ActionAfterCompletionType.CONTINUE);
        config.getWorkflows().add(assist);

        // 分类4：wf-hotel-booking（GENERAL workflow，Questioner 参数追问 → 中断恢复）
        WorkflowConfig hotel = new WorkflowConfig();
        hotel.setConfigName(TravelWorkflowGraphs.WF_HOTEL);
        hotel.setWorkflowIr(Map.of(
                "workflowId", TravelWorkflowGraphs.WF_HOTEL,
                "workflowName", TravelWorkflowGraphs.WF_HOTEL,
                "description", "预订酒店，需确认入住日期、晚数等信息"));
        hotel.setIntentName("酒店预订");
        hotel.setActionAfterCompletion(ActionAfterCompletionType.CONTINUE);
        config.getWorkflows().add(hotel);

        // 分类1 兜底：defaultWorkflow（意图不明 / 防环 force_default_workflow 收敛）。
        // 显式 CONTINUE：WorkflowConfig 默认是 WAITING_USER_INPUT——完成类型解析修复
        // （W5）后 completion 的 workflow_type 会按 DEFAULT 正确命中本上下文，若留默认值
        // 会在兜底回答后终止 run 而非收敛为任务结束（10000 finish）。
        WorkflowConfig def = new WorkflowConfig();
        def.setConfigName(TravelWorkflowGraphs.WF_DEFAULT);
        def.setWorkflowIr(Map.of(
                "workflowId", TravelWorkflowGraphs.WF_DEFAULT,
                "workflowName", TravelWorkflowGraphs.WF_DEFAULT,
                "description", "意图不明的兜底回答"));
        def.setActionAfterCompletion(ActionAfterCompletionType.CONTINUE);
        config.setDefaultWorkflow(def);

        // 分类5 / 分类6：子 Agent（name/description 直接进 LLM 分类 prompt）
        AgentMetadata flight = new AgentMetadata();
        flight.setId(TravelAgentIds.FLIGHT_QUERY_ID);
        flight.setName("机票查询");
        flight.setDescription("查询航班时刻、机票价格、航班动态");
        config.getChildAgentsMetadata().add(flight);

        AgentMetadata change = new AgentMetadata();
        change.setId(TravelAgentIds.TRIP_CHANGE_ID);
        change.setName("退改签");
        change.setDescription("机票退票、改签、行程变更");
        config.getChildAgentsMetadata().add(change);

        return config;
    }
}

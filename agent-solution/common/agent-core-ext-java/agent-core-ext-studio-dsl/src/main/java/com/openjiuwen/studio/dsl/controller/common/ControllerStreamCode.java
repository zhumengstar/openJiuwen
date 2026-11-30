/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

/**
 * Stream protocol codes consumed by the controller runtime, mirroring the Python
 * {@code jiuwen/orchestration/flow/stream/base.py:StreamCode} values (full enum).
 *
 * <p>Distinct from {@code multiagent.core.StreamCode}: that slice only enumerated the five
 * codes the multi-agent control flow classifies; this controller slice carries the full
 * controller protocol (START/END/BLOCKED/RESUME/TERMINATED/HANDOFF/INTERRUPT/...).</p>
 *
 * @since 0.1.1
 */
public enum ControllerStreamCode {
    /**
     * -1 — error frame ({@code StreamCode.ERROR}).
     */
    ERROR(-1),

    /**
     * -2 — workflow execution exception ({@code StreamCode.WORKFLOW_EXCEPTION}).
     */
    WORKFLOW_EXCEPTION(-2),

    /**
     * 0 — final message ({@code StreamCode.FINISH}).
     */
    FINISH(0),

    /**
     * 1000 — client should continue requesting ({@code StreamCode.CONTINUE}).
     */
    CONTINUE(1000),

    /**
     * 1206 — partial (streaming) output ({@code StreamCode.PARTIAL_CONTENT}).
     */
    PARTIAL_CONTENT(1206),

    /**
     * 1208 — intent recognition response ({@code StreamCode.INTENT_MSG}).
     */
    INTENT_MSG(1208),

    /**
     * 2000 — stream start ({@code StreamCode.START}).
     */
    START(2000),

    /**
     * 3000 — workflow start component began ({@code StreamCode.WORKFLOW_START}).
     */
    WORKFLOW_START(3000),

    /**
     * 4000 — workflow end component finished ({@code StreamCode.WORKFLOW_END}).
     */
    WORKFLOW_END(4000),

    /**
     * 5000 — component (message/end/questioner/planner) stream end ({@code StreamCode.MESSAGE_END}).
     */
    MESSAGE_END(5000),

    /**
     * 6000 — workflow node debug message ({@code StreamCode.WORKFLOW_NODE_MESSAGE}).
     */
    WORKFLOW_NODE_MESSAGE(6000),

    /**
     * 7000 — controller intermediate message ({@code StreamCode.CONTROLLER_INTERMEDIATE_MESSAGE}).
     */
    CONTROLLER_INTERMEDIATE_MESSAGE(7000),

    /**
     * 8000 — controller waits for user input ({@code StreamCode.CONTROLLER_WAIT_USER_INPUT_MESSAGE}).
     */
    CONTROLLER_WAIT_USER_INPUT_MESSAGE(8000),

    /**
     * 9000 — controller task start ({@code StreamCode.CONTROLLER_START_MESSAGE}).
     */
    CONTROLLER_START_MESSAGE(9000),

    /**
     * 10000 — controller task finish ({@code StreamCode.CONTROLLER_FINISH_MESSAGE}).
     */
    CONTROLLER_FINISH_MESSAGE(10000),

    /**
     * 11000 — workflow blocked/interrupted ({@code StreamCode.WORKFLOW_BLOCKED_MESSAGE}).
     */
    WORKFLOW_BLOCKED_MESSAGE(11000),

    /**
     * 12000 — workflow resumed ({@code StreamCode.WORKFLOW_RESUME_MESSAGE}).
     */
    WORKFLOW_RESUME_MESSAGE(12000),

    /**
     * 13000 — task terminated ({@code StreamCode.TASK_TERMINATED_MESSAGE}).
     */
    TASK_TERMINATED_MESSAGE(13000),

    /**
     * 14000 — controller calls another agent ({@code StreamCode.CONTROLLER_AGENT_HANDOFF_MESSAGE}).
     */
    CONTROLLER_AGENT_HANDOFF_MESSAGE(14000),

    /**
     * 15000 — controller agent interrupt ({@code StreamCode.CONTROLLER_AGENT_INTERRUPT_MESSAGE}).
     */
    CONTROLLER_AGENT_INTERRUPT_MESSAGE(15000),

    /**
     * 16000 — PlanExecute scene match ({@code StreamCode.PE_SCENE_MATCH}).
     */
    PE_SCENE_MATCH(16000),

    /**
     * 17000 — PlanExecute plan end ({@code StreamCode.PE_PLAN_END}).
     */
    PE_PLAN_END(17000),

    /**
     * 18000 — PlanExecute step start ({@code StreamCode.PE_STEP_START}).
     */
    PE_STEP_START(18000),

    /**
     * 19000 — PlanExecute step end ({@code StreamCode.PE_STEP_END}).
     */
    PE_STEP_END(19000),

    /**
     * 20000 — PlanExecute task complete ({@code StreamCode.PE_TASK_COMPLETE}).
     */
    PE_TASK_COMPLETE(20000),

    /**
     * 21000 — PlanExecute function call ({@code StreamCode.PE_FUNCTION_CALL}).
     */
    PE_FUNCTION_CALL(21000),

    /**
     * 22000 — PlanExecute API exec data ({@code StreamCode.PE_API_EXEC_DATA}).
     */
    PE_API_EXEC_DATA(22000),

    /**
     * 23000 — PlanExecute function call end ({@code StreamCode.PE_FUNCTION_CALL_END}).
     */
    PE_FUNCTION_CALL_END(23000),

    /**
     * 24000 — statistic data ({@code StreamCode.STATISTIC_DATA}).
     */
    STATISTIC_DATA(24000),

    /**
     * 25000 — summary response ({@code StreamCode.SUMMARY_RESPONSE}).
     */
    SUMMARY_RESPONSE(25000);

    private final int value;

    ControllerStreamCode(int value) {
        this.value = value;
    }

    /**
     * value.
     *
     * @return int protocol value
     * @since 0.1.1
     */
    public int getValue() {
        return value;
    }
}

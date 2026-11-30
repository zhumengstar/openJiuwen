/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.stream;

import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.context.NodeExecutionInfo;
import com.openjiuwen.studio.dsl.controller.handler.WorkflowHandler;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stream frame factory of the controller runtime, mirroring the Python {@code ControllerMode}
 * frame producers ({@code _create_task_end_message} / {@code _create_intermediate_message} /
 * {@code _create_interrupt_message} / {@code _create_handoff_stream_data} /
 * {@code _yield_question_stream} / {@code _yield_message_stream} / the ERROR frame of
 * {@code stream}).
 *
 * @since 0.1.1
 */
public final class StreamDataFactory {
    private StreamDataFactory() {
    }

    /**
     * Python {@code ControllerMode.stream} START frame (9000).
     *
     * @param executionId execution id
     * @return start frame
     * @since 0.1.1
     */
    public static StreamData taskStart(String executionId) {
        return new StreamData(9000, "task start", Map.of(), executionId);
    }

    /**
     * Python {@code _create_task_end_message} parity — 10000 FINISH frame.
     *
     * @param executionId execution id
     * @return task end frame
     * @since 0.1.1
     */
    public static StreamData taskEnd(String executionId) {
        return new StreamData(10000, "task end", Map.of(), executionId);
    }

    /**
     * Python {@code _create_intermediate_message} parity — 7000 frame carrying the aggregated
     * chat history as {@code answer}.
     *
     * @param executionId execution id
     * @param messages chat history messages
     * @return intermediate frame
     * @since 0.1.1
     */
    public static StreamData intermediate(String executionId, List<Map<String, Object>> messages) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("answer", messages == null ? new ArrayList<>() : new ArrayList<>(messages));
        return new StreamData(7000, "intermediate message", data, executionId);
    }

    /**
     * Python {@code _create_interrupt_message} parity — 15000 frame.
     *
     * @param executionId execution id
     * @return interrupt frame
     * @since 0.1.1
     */
    public static StreamData interrupt(String executionId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("type", "controller_agent_interrupt");
        data.put("reason", "任务被中断");
        data.put("task_id", executionId);
        data.put("message", "控制器任务执行被中断");
        return new StreamData(15000, "controller_agent_interrupt", data, executionId);
    }

    /**
     * Python {@code _create_handoff_stream_data} parity — 14000 frame with
     * {@code target_agent} envelope.
     *
     * @param task handoff task
     * @param handoffType handoff direction
     * @param executionId execution id
     * @return handoff frame
     * @since 0.1.1
     */
    public static StreamData handoff(Task task, HandoffType handoffType, String executionId) {
        Map<String, Object> inputData = task.getInputData();
        String prefix = handoffType == HandoffType.AGENT_HANDOFF_TO_CHILD ? "child" : "father";
        String msg = handoffType == HandoffType.AGENT_HANDOFF_TO_CHILD
                ? "agent_handoff_to_child" : "agent_handoff_to_father";

        Map<String, Object> targetAgent = new LinkedHashMap<>();
        targetAgent.put("id", inputData.get(prefix + "_agent_id"));
        targetAgent.put("name", inputData.get(prefix + "_agent_name"));
        targetAgent.put("description", inputData.get(prefix + "_agent_description"));

        Map<String, Object> handoffData = new LinkedHashMap<>();
        handoffData.put("type", handoffType.getValue());
        handoffData.put("target_agent", targetAgent);
        handoffData.put("query", inputData.get("query"));
        handoffData.put("task_id", task.getId());
        handoffData.put("input_data", inputData);

        return new StreamData(14000, msg, handoffData, executionId);
    }

    /**
     * Python {@code _handle_workflow_completion} TERMINATE branch — 13000 task-terminated
     * frame (payload via {@code create_workflow_jump_debug_data} parity).
     *
     * @param executionId execution id
     * @param query user query
     * @param currentNode current node info, may be null
     * @param intentName intent name, mirrored onto {@code intent_id}/{@code intent_name}
     * @return terminated frame
     * @since 0.1.1
     */
    public static StreamData taskTerminated(String executionId, String query,
            NodeExecutionInfo currentNode, String intentName) {
        Map<String, Object> data = WorkflowHandler.createWorkflowJumpDebugData(query, intentName,
                currentNode);
        return new StreamData(13000, "task_terminated_message", data, executionId);
    }

    /**
     * Python {@code _yield_question_stream} parity — partial + message-end pair for a question.
     *
     * @param question question text
     * @param executionId execution id
     * @return two frames: 1206 partial + 5000 message end
     * @since 0.1.1
     */
    public static List<StreamData> questionStream(String question, String executionId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("answer", question);
        data.put("node_type", "jiuwen.questioner");
        data.put("node_id", "controller_ask");
        data.put("node_name", "控制器");
        return List.of(
                new StreamData(1206, "", data, executionId),
                new StreamData(5000, "", data, executionId));
    }

    /**
     * Python {@code _yield_message_stream} parity — partial + message-end pair for a message.
     *
     * @param message message text
     * @param executionId execution id
     * @return two frames: 1206 partial + 5000 message end
     * @since 0.1.1
     */
    public static List<StreamData> messageStream(String message, String executionId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("answer", message);
        data.put("node_type", "jiuwen.message");
        data.put("node_id", "global_intent");
        data.put("node_name", "控制器");
        return List.of(
                new StreamData(1206, "", data, executionId),
                new StreamData(5000, "", data, executionId));
    }

    /**
     * Python {@code ControllerMode.stream} ERROR frame parity.
     *
     * @param executionId execution id
     * @param code error code
     * @param message error message
     * @param nodeName node name
     * @return error frame
     * @since 0.1.1
     */
    public static StreamData error(String executionId, int code, String message, String nodeName) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("code", code);
        data.put("message", message);
        data.put("node_name", nodeName);
        return new StreamData(-1, "fail", data, executionId);
    }

    /**
     * Python {@code ControllerMode.stream} ERROR frame, non-business branch parity —
     * {@code data=dict(message=..., node_name=...)} without a {@code code} key
     * ({@code control_mode.py:176-184}); only the JiuWenBaseException branch carries a code.
     *
     * @param executionId execution id
     * @param message error message
     * @param nodeName node name
     * @return error frame without code key
     * @since 0.1.1
     */
    public static StreamData errorNoCode(String executionId, String message, String nodeName) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("message", message);
        data.put("node_name", nodeName);
        return new StreamData(-1, "fail", data, executionId);
    }

    /**
     * Python {@code _execute_end_workflow_and_return_max_iterations_error} ERROR frame parity.
     *
     * @param executionId execution id
     * @param answer error answer text
     * @param finalMessage final message content, may be null
     * @param errorCode error code
     * @return error frame
     * @since 0.1.1
     */
    public static StreamData maxIterationError(String executionId, String answer, Object finalMessage,
            int errorCode) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("code", errorCode);
        data.put("message", answer);
        data.put("node_name", "控制器");
        if (finalMessage != null) {
            data.put("final_message", finalMessage);
        }
        return new StreamData(-1, "fail", data, executionId);
    }

    /**
     * Python {@code _execute_end_workflow_and_return_max_iterations_error} FINISH frame parity.
     *
     * @param executionId execution id
     * @param answer error answer text
     * @param finalMessage final message content, may be null
     * @return finish frame
     * @since 0.1.1
     */
    public static StreamData maxIterationFinish(String executionId, String answer, Object finalMessage) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("answer", answer);
        if (finalMessage != null) {
            data.put("final_message", finalMessage);
        }
        return new StreamData(10000, "task end", data, executionId);
    }

    /**
     * Handoff type of a handoff frame, mirroring the Python {@code HandoffType} enum.
     *
     * @since 0.1.1
     */
    public enum HandoffType {
        /**
         * Hand off to a child agent.
         */
        AGENT_HANDOFF_TO_CHILD("agent_handoff_to_child"),

        /**
         * Hand off to the parent agent.
         */
        AGENT_HANDOFF_TO_FATHER("agent_handoff_to_father");

        private final String value;

        HandoffType(String value) {
            this.value = value;
        }

        /**
         * value.
         *
         * @return string value
         * @since 0.1.1
         */
        public String getValue() {
            return value;
        }
    }
}

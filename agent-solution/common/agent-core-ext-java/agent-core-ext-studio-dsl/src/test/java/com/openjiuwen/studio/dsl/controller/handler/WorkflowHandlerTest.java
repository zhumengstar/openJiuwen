/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.controller.StartNodeIrFixtures;
import com.openjiuwen.studio.dsl.controller.common.Message;
import com.openjiuwen.studio.dsl.controller.common.MessageSubType;
import com.openjiuwen.studio.dsl.controller.common.MessageType;
import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.common.TaskSubType;
import com.openjiuwen.studio.dsl.controller.common.TaskType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowConstants;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.WorkflowConfig;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.controller.context.NodeExecutionInfo;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.context.WorkflowStatus;
import com.openjiuwen.studio.dsl.controller.stream.StreamDataFactory;
import com.openjiuwen.studio.dsl.controller.workflow.ControllerWorkflowExecutor;
import com.openjiuwen.studio.dsl.controller.workflow.WorkflowRun;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link WorkflowHandler} stream classification against the Python oracle
 * {@code task_executor/handler/workflow_handler.py}: end frame → completion message,
 * questioner/QA interrupt → QUESTIONER_ASK interrupt + 11000 blocked frame, resume on
 * INTERRUPTED status, missing-param question suppression on resume.
 *
 * @since 0.1.1
 */
class WorkflowHandlerTest {
    /** oracle {@code create_workflow_jump_debug_data}(workflow_handler.py:244-268) 的 10 键载荷。 */
    private static final List<String> JUMP_DEBUG_DATA_KEYS = List.of("node_id", "node_name",
            "node_type", "workflow_name", "workflow_id", "query", "intent_id", "intent_name",
            "time", "execution_id");

    private static WorkflowConfig workflow(String name) {
        WorkflowConfig config = new WorkflowConfig();
        config.setConfigName(name);
        config.setWorkflowIr(Map.of("workflowId", "wf-" + name, "workflowName", name));
        return config;
    }

    private static ControllerConfig configWith(String name) {
        ControllerConfig config = new ControllerConfig();
        config.setTaskId("task-1");
        config.getWorkflows().add(workflow(name));
        return config;
    }

    private static Task workflowStartTask(ContextManager cm, String name, String query) {
        WorkflowContext wf = cm.getWorkflowContextById("wf-" + name, WorkflowType.GENERAL);
        Map<String, Object> inputData = new LinkedHashMap<>();
        inputData.put("query", query);
        inputData.put("workflow_req_params", Map.of("global_variables", Map.of()));
        return new Task(TaskType.WORKFLOW_START, inputData, wf, null, null, null, null,
                TaskSubType.STARTED_FROM_CONTROLLER, false);
    }

    private static StreamData endFrame(Map<String, Object> data) {
        Map<String, Object> full = new LinkedHashMap<>(data);
        full.put("node_type", "end"); // Python WORKFLOW_END_TYPE check
        return new StreamData(0, "finish", full, "exec-1");
    }

    private static StreamData messageEndFrame(String answer) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("answer", answer);
        data.put("node_type", "message");
        return new StreamData(5000, "message_end", data, "exec-1");
    }

    private static StreamData interruptFrame() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("node_id", "qa-1");
        data.put("node_name", "qa");
        data.put("node_type", "questioner");
        data.put("should_interrupt", true);
        return new StreamData(1000, "success", data, "exec-1");
    }

    private static void drain(Iterator<Object> chunks) {
        while (chunks.hasNext()) {
            chunks.next();
        }
    }

    /**
     * 取帧载荷为 {@code Map<String, Object>};类型不符即断言失败(避免无判别的向下强转)。
     *
     * @param frame 待取载荷的流帧
     * @return 帧载荷,以 {@code Map<String, Object>} 视角访问;非 Map 载荷时断言失败
     */
    private static Map<String, Object> payloadOf(StreamData frame) {
        Object raw = frame.getData();
        if (!(raw instanceof Map<?, ?> map)) {
            throw new AssertionError("帧载荷不是 Map: " + raw);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            payload.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return payload;
    }

    /**
     * Stub executor that replays pre-built frames and records the create/resume path.
     */
    private static final class StubExecutor implements ControllerWorkflowExecutor {
        private final List<Object> frames = new ArrayList<>();
        private Map<String, Object> runtimeContext = Map.of();
        private boolean resumed;

        StubExecutor(StreamData... frames) {
            for (StreamData frame : frames) {
                this.frames.add(frame);
            }
        }

        StubExecutor(Message... frames) {
            for (Message frame : frames) {
                this.frames.add(frame);
            }
        }

        StubExecutor(Map<String, Object> runtimeContext, StreamData... frames) {
            this(frames);
            this.runtimeContext = runtimeContext;
        }

        @Override
        public WorkflowRun createRun(WorkflowContext context, String conversationId) {
            return new StubRun(frames, runtimeContext);
        }

        @Override
        public WorkflowRun resumeRun(WorkflowContext context, String conversationId, Object checkpoint) {
            resumed = true;
            return new StubRun(frames, runtimeContext);
        }
    }

    private static final class StubRun implements WorkflowRun {
        private final List<Object> frames;
        private final Map<String, Object> runtimeContext;
        private boolean cleaned;

        StubRun(List<Object> frames, Map<String, Object> runtimeContext) {
            this.frames = frames;
            this.runtimeContext = runtimeContext;
        }

        @Override
        public Iterator<Object> astream(Map<String, Object> workflowInput) {
            return frames.iterator();
        }

        @Override
        public Object getWorkflowState() {
            return Map.of("checkpoint", 1);
        }

        @Override
        public String getExecuteStatus() {
            return "running";
        }

        @Override
        public Map<String, Object> getRuntimeContext() {
            return runtimeContext;
        }

        @Override
        public void cleanup(boolean preserveState) {
            this.cleaned = true;
        }
    }

    @Test
    void questionerInterruptStillMarksInterruptedWithCheckpoint() {
        // oracle finally 兜底(workflow_handler.py:1010-1014):questioner 中断已检出但异常打断了
        // 循环内的 handleWorkflowInterruption 时,finally 必须补置 INTERRUPTED+checkpoint,
        // 否则下一轮走首发执行而非恢复(触发 111121)
        ContextManager cm = new ContextManager(configWith("a"));
        WorkflowHandler handler = new WorkflowHandler(cm, new InterruptThenThrowExecutor());

        assertThatThrownBy(() -> handler.astreamHandle(workflowStartTask(cm, "a", "帮我查余额")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("executor blew up after the interrupt frame");

        assertThat(cm.getWorkflowStatus("wf-a", WorkflowType.GENERAL))
                .contains(WorkflowStatus.INTERRUPTED);
        assertThat(cm.getWorkflowContextById("wf-a", WorkflowType.GENERAL).getState()).isNotNull();
    }

    /** 先产一帧 questioner 中断、再抛异常的运行:验证 finally 兜底仍置 INTERRUPTED。 */
    private static final class InterruptThenThrowExecutor implements ControllerWorkflowExecutor {
        @Override
        public WorkflowRun createRun(WorkflowContext context, String conversationId) {
            return runOf();
        }

        @Override
        public WorkflowRun resumeRun(WorkflowContext context, String conversationId, Object checkpoint) {
            return runOf();
        }

        private WorkflowRun runOf() {
            return new WorkflowRun() {
                @Override
                public Iterator<Object> astream(Map<String, Object> input) {
                    return new Iterator<>() {
                        private int index;

                        @Override
                        public boolean hasNext() {
                            return true;
                        }

                        @Override
                        public Object next() {
                            if (index++ == 0) {
                                return interruptFrame();
                            }
                            throw new IllegalStateException("executor blew up after the interrupt frame");
                        }
                    };
                }

                @Override
                public Object getWorkflowState() {
                    return Map.of("checkpoint", 1);
                }

                @Override
                public String getExecuteStatus() {
                    return "running";
                }

                @Override
                public Map<String, Object> getRuntimeContext() {
                    return Map.of();
                }

                @Override
                public void cleanup(boolean preserveState) {
                }
            };
        }
    }

    @Test
    void endFrameProducesCompletionMessage() {
        ContextManager cm = new ContextManager(configWith("a"));
        StubExecutor executor = new StubExecutor(
                messageEndFrame("你好"),
                endFrame(Map.of("user_fields", Map.of("action_after_completion", "Continue"))));
        WorkflowHandler handler = new WorkflowHandler(cm, executor);

        Iterator<Object> result = handler.astreamHandle(workflowStartTask(cm, "a", "你好"));

        List<Object> chunks = new ArrayList<>();
        while (result.hasNext()) {
            chunks.add(result.next());
        }

        assertThat(chunks).anyMatch(item -> item instanceof Message message
                && message.isWorkflowCompletion());
        assertThat(cm.getWorkflowContextById("wf-a", WorkflowType.GENERAL).getStatus())
                .isEqualTo(WorkflowStatus.COMPLETED);
        assertThat(cm.getWorkflowContextById("wf-a", WorkflowType.GENERAL).getState()).isNull();
        assertThat(cm.getWorkflowContextById("wf-a", WorkflowType.GENERAL).getActionAfterCompletion())
                .isEqualTo(com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType.CONTINUE);
    }

    @Test
    void questionerInterruptProducesInterruptMessageAndBlockedFrame() {
        ContextManager cm = new ContextManager(configWith("a"));
        StubExecutor executor = new StubExecutor(interruptFrame());
        WorkflowHandler handler = new WorkflowHandler(cm, executor);

        Iterator<Object> result = handler.astreamHandle(workflowStartTask(cm, "a", "帮我查余额"));

        List<Object> chunks = new ArrayList<>();
        while (result.hasNext()) {
            chunks.add(result.next());
        }

        Message interrupt = null;
        StreamData blocked = null;
        for (Object chunk : chunks) {
            if (chunk instanceof Message message && message.isWorkflowInterrupt()) {
                interrupt = message;
            }
            if (chunk instanceof StreamData data && data.getCode() == 11000) {
                blocked = data;
            }
        }
        assertThat(interrupt).isNotNull();
        assertThat(interrupt.getSubType()).isEqualTo(MessageSubType.QUESTIONER_ASK);
        assertThat(blocked).isNotNull();
        // D-19: 11000 载荷 = oracle create_workflow_jump_debug_data 10 键
        Map<String, Object> blockedData = payloadOf(blocked);
        assertThat(blockedData).containsOnlyKeys(JUMP_DEBUG_DATA_KEYS);
        assertThat(blockedData.get("node_id")).isEqualTo("");
        assertThat(blockedData.get("intent_id")).isEqualTo("a"); // 第二参数 = workflowContext.getWorkflowName()
        assertThat(blockedData.get("workflow_id")).isEqualTo("wf-a");
        // 累积器 execution_id 初始为空串(oracle :956-963;questioner 中断帧非 message-end 不改写)
        assertThat(blockedData.get("execution_id")).isEqualTo("");
        assertThat(blockedData.get("time"))
                .isInstanceOfSatisfying(Number.class, time -> assertThat(time.longValue()).isPositive());
        assertThat(cm.getWorkflowContextById("wf-a", WorkflowType.GENERAL).getStatus())
                .isEqualTo(WorkflowStatus.INTERRUPTED);
        // interrupt checkpoint preserved for resume
        assertThat(cm.getWorkflowContextById("wf-a", WorkflowType.GENERAL).getState())
                .isNotNull();
    }

    @Test
    void interruptedWorkflowUsesResumeRunAndEmitsResumeFrame() {
        ContextManager cm = new ContextManager(configWith("a"));
        // D-21: 12000 门槛 = INTERRUPTED && has_intent_in_history(oracle
        // _generate_workflow_resume_message)→ 恢复前历史须含该工作流名
        cm.addUserMessage("继续", null, true);
        cm.addIntentToLatestUserMessage("a");
        cm.updateWorkflowStatus("wf-a", WorkflowType.GENERAL, WorkflowStatus.INTERRUPTED, null);
        cm.setWorkflowState("wf-a", WorkflowType.GENERAL, Map.of("checkpoint", 9));
        StubExecutor executor = new StubExecutor(endFrame(Map.of("user_fields", Map.of())));
        WorkflowHandler handler = new WorkflowHandler(cm, executor);

        Iterator<Object> result = handler.astreamHandle(workflowStartTask(cm, "a", "继续"));

        List<Object> chunks = new ArrayList<>();
        while (result.hasNext()) {
            chunks.add(result.next());
        }
        assertThat(executor.resumed).isTrue();
        assertThat(chunks).anyMatch(item -> item instanceof StreamData data
                && data.getCode() == 12000);
        // D-19: 12000 载荷 10 键;本用例无 current_node → 六字段空串
        StreamData resume = null;
        for (Object chunk : chunks) {
            if (chunk instanceof StreamData data && data.getCode() == 12000) {
                resume = data;
            }
        }
        assertThat(resume).isNotNull();
        Map<String, Object> resumeData = payloadOf(resume);
        assertThat(resumeData).containsOnlyKeys(JUMP_DEBUG_DATA_KEYS);
        assertThat(resumeData.get("node_id")).isEqualTo("");
        assertThat(resumeData.get("workflow_id")).isEqualTo("");
        assertThat(resumeData.get("intent_id")).isEqualTo("a");
        assertThat(resumeData.get("query")).isEqualTo("继续");
        assertThat(resumeData.get("execution_id")).isEqualTo("");
        assertThat(resumeData.get("time"))
                .isInstanceOfSatisfying(Number.class, time -> assertThat(time.longValue()).isPositive());
    }

    @Test
    void resumeFrameSuppressedWhenIntentAbsentFromHistory() {
        // INTERRUPTED + 历史无该意图 → 无 12000 帧;历史含意图 → 有(oracle
        // _generate_workflow_resume_message:intent_in_history && INTERRUPTED 才发)
        ContextManager cm = new ContextManager(configWith("a"));
        cm.updateWorkflowStatus("wf-a", WorkflowType.GENERAL, WorkflowStatus.INTERRUPTED, null);
        WorkflowHandler handler = new WorkflowHandler(cm, new StubExecutor(endFrame(Map.of())));
        List<Object> chunks = new ArrayList<>();
        handler.astreamHandle(workflowStartTask(cm, "a", "继续")).forEachRemaining(chunks::add);
        assertThat(chunks).isNotEmpty(); // 门槛只压 12000 帧,恢复执行本身照常
        assertThat(chunks).noneMatch(c -> c instanceof StreamData s && s.getCode() == 12000);

        ContextManager withIntent = new ContextManager(configWith("a"));
        withIntent.updateWorkflowStatus("wf-a", WorkflowType.GENERAL, WorkflowStatus.INTERRUPTED, null);
        withIntent.addUserMessage("继续", null, true);
        withIntent.addIntentToLatestUserMessage("a");
        WorkflowHandler resumed = new WorkflowHandler(withIntent, new StubExecutor(endFrame(Map.of())));
        List<Object> resumedChunks = new ArrayList<>();
        resumed.astreamHandle(workflowStartTask(withIntent, "a", "继续")).forEachRemaining(resumedChunks::add);
        assertThat(resumedChunks).anyMatch(c -> c instanceof StreamData s && s.getCode() == 12000);
    }

    @Test
    void loadControllerContextNullStateIsNoOpNotReset() {
        ContextManager cm = new ContextManager(null);
        cm.markTaskEnd();
        cm.loadControllerContext(null); // oracle: load_controller_context(None) 什么都不做
        assertThat(cm.isTaskEnd()).isTrue();
    }

    @Test
    void fixedResponseMessageTaskYieldsEndMessage() {
        ContextManager cm = new ContextManager(configWith("a"));
        WorkflowHandler handler = new WorkflowHandler(cm, null);
        Map<String, Object> inputData = new LinkedHashMap<>();
        inputData.put("response", "您好，请问有什么可以帮您？");
        inputData.put("termination", true);
        Task task = new Task(TaskType.WORKFLOW_MESSAGE, inputData);

        Iterator<Object> result = handler.astreamHandle(task);

        List<Object> chunks = new ArrayList<>();
        while (result.hasNext()) {
            chunks.add(result.next());
        }
        assertThat(chunks).hasSize(1);
        Object chunk = chunks.get(0);
        assertThat(chunk).isInstanceOf(Message.class);
        if (chunk instanceof Message message) {
            assertThat(message.getMessageType()).isEqualTo(MessageType.WORKFLOW_MESSAGE);
            assertThat(((Map<?, ?>) message.getContent()).get("message"))
                    .isEqualTo("您好，请问有什么可以帮您？");
        }
    }

    @Test
    void missingParamsQuestionSuppressedOnResume() {
        ControllerConfig config = configWith("a");
        // real IR shape: card_no is a required start-node user field (C-1 derived workflow_parameters)
        Object firstWorkflow = config.getWorkflows().get(0);
        if (!(firstWorkflow instanceof WorkflowConfig wf)) {
            throw new AssertionError("config.getWorkflows().get(0) 不是 WorkflowConfig");
        }
        Map<String, Object> ir = new LinkedHashMap<>(StartNodeIrFixtures.startNodeIr("card_no"));
        ir.put("workflowId", "wf-a");
        ir.put("workflowName", "a");
        wf.setWorkflowIr(ir);

        ContextManager cm = new ContextManager(config);
        cm.updateWorkflowStatus("wf-a", WorkflowType.GENERAL, WorkflowStatus.INTERRUPTED, null);
        StubExecutor executor = new StubExecutor(endFrame(Map.of("user_fields", Map.of())));
        WorkflowHandler handler = new WorkflowHandler(cm, executor);

        Iterator<Object> result = handler.astreamHandle(workflowStartTask(cm, "a", "继续"));

        List<Object> chunks = new ArrayList<>();
        while (result.hasNext()) {
            chunks.add(result.next());
        }
        // resume suppresses the missing-param question — no CONTROLLER_ASK interrupt
        assertThat(chunks).noneMatch(item -> item instanceof Message message
                && message.getSubType() == MessageSubType.CONTROLLER_ASK);
    }

    @Test
    void endOutputSyncsToSharedStoresForNextWorkflow() {
        ControllerConfig config = configWith("a");
        ContextManager cm = new ContextManager(config);
        // 预置 controller_global_variables.card_no 旧值 + workflow_req_params.global_variables 旧值
        Map<String, Object> controllerVars = new LinkedHashMap<>();
        controllerVars.put("card_no", "旧卡号");
        cm.setGlobalVariables(WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, controllerVars);
        Map<String, Object> reqParams = new LinkedHashMap<>();
        reqParams.put("global_variables", new LinkedHashMap<>(Map.of("card_no", "旧卡号")));
        cm.setGlobalVariables(WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY, reqParams);

        StubExecutor executor = new StubExecutor(endFrame(Map.of("user_fields",
                Map.of("card_no", "新卡号"))));
        WorkflowHandler handler = new WorkflowHandler(cm, executor);
        drain(handler.astreamHandle(workflowStartTask(cm, "a", "查")));

        // C-8: end 输出同步进 controller_global_variables 与 workflow_req_params.global_variables,
        // 后续工作流 prepareGlobalVariables(request>global>controller)读到新值
        assertThat(String.valueOf(cm.getGlobalVariables(
                WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, Map.of()))).contains("新卡号");
        Map<?, ?> updated = (Map<?, ?>) cm.getGlobalVariables(
                WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY, Map.of());
        assertThat(updated.get("global_variables")).isEqualTo(Map.of("card_no", "新卡号"));
    }

    @Test
    void streamFinishSyncsRuntimeRequestVariablesToSharedStores() {
        ControllerConfig config = configWith("a");
        ContextManager cm = new ContextManager(config);
        Map<String, Object> controllerVars = new LinkedHashMap<>();
        controllerVars.put("card_no", "旧卡号");
        controllerVars.put("region", "旧区域");
        cm.setGlobalVariables(WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, controllerVars);
        Map<String, Object> contextRequestVars = new LinkedHashMap<>();
        contextRequestVars.put("card_no", "请求卡号");
        contextRequestVars.put("region", "请求区域");
        cm.setGlobalVariables("_request", contextRequestVars);
        // 实例运行期的 _request 才是权威值：end 输出镜像进实例,finally 再回写共享存储
        Map<String, Object> runtimeRequestVars = new LinkedHashMap<>();
        runtimeRequestVars.put("card_no", "请求卡号");
        runtimeRequestVars.put("region", "运行期区域");
        Map<String, Object> runtimeContext = new LinkedHashMap<>();
        runtimeContext.put("_request", runtimeRequestVars);

        StubExecutor executor = new StubExecutor(runtimeContext, endFrame(Map.of("user_fields",
                Map.of("card_no", "新卡号"))));
        WorkflowHandler handler = new WorkflowHandler(cm, executor);
        drain(handler.astreamHandle(workflowStartTask(cm, "a", "查")));

        // oracle _update_output_global_variables_for_request (:1506-1538): end 输出镜像进实例 request_variables
        Map<?, ?> instanceRequestVars = (Map<?, ?>) runtimeContext.get("_request");
        assertThat(instanceRequestVars.get("card_no")).isEqualTo("新卡号");
        // oracle _sync_request_variables (:1907-1935) 于 finally: 实例 request_variables 覆盖 controller 全局变量
        // 并发布 REQUEST_VARIABLES
        Map<?, ?> storedControllerVars = (Map<?, ?>) cm.getGlobalVariables(
                WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, Map.of());
        assertThat(storedControllerVars.get("card_no")).isEqualTo("新卡号");
        assertThat(storedControllerVars.get("region")).isEqualTo("运行期区域");
        Map<?, ?> storedRequestVars = (Map<?, ?>) cm.getGlobalVariables("_request", Map.of());
        assertThat(storedRequestVars.get("region")).isEqualTo("运行期区域");
    }

    @Test
    void workflowInterruptMessageMarksWorkflowInterruptedWithCheckpoint() {
        ControllerConfig config = configWith("a");
        ContextManager cm = new ContextManager(config);
        Message interrupt = new Message(MessageType.WORKFLOW_INTERRUPT,
                Map.of("question", "补充卡号?"), Map.of(), null);
        StubExecutor executor = new StubExecutor(interrupt);
        WorkflowHandler handler = new WorkflowHandler(cm, executor);

        List<Object> chunks = new ArrayList<>();
        handler.astreamHandle(workflowStartTask(cm, "a", "查")).forEachRemaining(chunks::add);

        // C-11: 中断 Message 照常下发(下游 ControllerMode.handleControllerMessage 处理),
        // 工作流置 INTERRUPTED 且 checkpoint 保留(下一轮走恢复)
        assertThat(chunks).anyMatch(item -> item instanceof Message message
                && message.isWorkflowInterrupt());
        assertThat(cm.getWorkflowStatus("wf-a", WorkflowType.GENERAL))
                .contains(WorkflowStatus.INTERRUPTED);
        assertThat(cm.getWorkflowContextById("wf-a", WorkflowType.GENERAL).getState()).isNotNull();
    }

    @Test
    void jumpDebugDataCarriesTenKeysWithEmptyStringsWhenNodeMissing() {
        Map<String, Object> data = WorkflowHandler.createWorkflowJumpDebugData("查", "查订单", null);
        assertThat(data).containsOnlyKeys(JUMP_DEBUG_DATA_KEYS);
        assertThat(data.get("node_id")).isEqualTo(""); // null → 空串,非 null
        assertThat(data.get("intent_id")).isEqualTo("查订单");
        assertThat(data.get("time"))
                .isInstanceOfSatisfying(Number.class, time -> assertThat(time.longValue()).isPositive());
    }

    @Test
    void jumpDebugDataCarriesNodeFieldsAndQueryWhenNodePresent() {
        NodeExecutionInfo node = new NodeExecutionInfo();
        node.setNodeId("n-1");
        node.setNodeName("查询订单");
        node.setNodeType("service");
        node.setWorkflowId("wf-a");
        node.setWorkflowName("a");
        node.setExecutionId("exec-1");

        Map<String, Object> data = WorkflowHandler.createWorkflowJumpDebugData("查", "查订单", node);

        assertThat(data).containsOnlyKeys(JUMP_DEBUG_DATA_KEYS);
        assertThat(data.get("node_id")).isEqualTo("n-1");
        assertThat(data.get("node_name")).isEqualTo("查询订单");
        assertThat(data.get("node_type")).isEqualTo("service");
        assertThat(data.get("workflow_name")).isEqualTo("a");
        assertThat(data.get("workflow_id")).isEqualTo("wf-a");
        assertThat(data.get("execution_id")).isEqualTo("exec-1");
        assertThat(data.get("query")).isEqualTo("查");
        // oracle: intent_id 与 intent_name 同源(create_workflow_jump_debug_data 第二参数)
        assertThat(data.get("intent_id")).isEqualTo(data.get("intent_name")).isEqualTo("查订单");
        assertThat(data.get("time"))
                .isInstanceOfSatisfying(Number.class, time -> assertThat(time.longValue()).isPositive());
    }

    @Test
    void taskTerminatedFrameCarriesTenKeyDebugPayload() {
        StreamData frame = StreamDataFactory.taskTerminated("exec-1", "查", null, "查订单");

        assertThat(frame.getCode()).isEqualTo(13000);
        Map<String, Object> data = payloadOf(frame);
        assertThat(data).containsOnlyKeys(JUMP_DEBUG_DATA_KEYS);
        assertThat(data.get("node_id")).isEqualTo(""); // 无 current_node → 空串
        assertThat(data.get("intent_name")).isEqualTo("查订单");
        assertThat(data.get("execution_id")).isEqualTo("");
        assertThat(data.get("time"))
                .isInstanceOfSatisfying(Number.class, time -> assertThat(time.longValue()).isPositive());
    }

    @Test
    void intentDetectionAccumulatorStoresEmptyNodeFieldsNotNull() {
        ContextManager cm = new ContextManager(configWith("a"));
        WorkflowContext wf = cm.getWorkflowContextById("wf-a", WorkflowType.GENERAL);
        Message interrupt = new Message(MessageType.WORKFLOW_INTERRUPT,
                Map.of("question", "补充卡号?"), Map.of(), null);
        WorkflowHandler handler = new WorkflowHandler(cm, new StubExecutor(interrupt));

        handler.streamExecuteWorkflowForIntentDetection(Map.of(), wf, "conv-1");

        // 意图识别路径的累积器经 handleWorkflowInterruption 落进 context,被 12000/13000
        // 载荷读取:节点派生字段须为空串(oracle 累积器 :956-963 语义),不得为 null
        NodeExecutionInfo node = wf.getCurrentNodeInfo();
        assertThat(node).isNotNull();
        assertThat(node.getNodeId()).isEqualTo("");
        assertThat(node.getNodeName()).isEqualTo("");
        assertThat(node.getNodeType()).isEqualTo("");
        assertThat(node.getExecutionId()).isEqualTo("");
        assertThat(node.getWorkflowId()).isEqualTo("wf-a");
        assertThat(node.getWorkflowName()).isEqualTo("a");
    }

    @Test
    void processStreamOutputRaisesOnStreamDataError() {
        StreamData error = new StreamData(-1, "fail", Map.of("code", 101121), "");
        assertThatThrownBy(() -> WorkflowHandler.processStreamOutput(error))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> WorkflowHandler.processStreamOutput(Map.of("type", "x")))
                .isInstanceOf(IllegalStateException.class); // 非 StreamData 也抛(oracle)
        Map<String, Object> ok = WorkflowHandler.processStreamOutput(new StreamData(5000, "", Map.of(), ""));
        assertThat(ok).containsEntry("workflow_state", "running");
    }
}

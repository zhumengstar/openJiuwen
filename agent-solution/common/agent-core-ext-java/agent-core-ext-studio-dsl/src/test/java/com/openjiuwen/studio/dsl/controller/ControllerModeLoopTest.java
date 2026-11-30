/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.HandlerType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.config.AgentMetadata;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.GlobalIntentConfig;
import com.openjiuwen.studio.dsl.controller.config.WorkflowConfig;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.context.WorkflowStatus;
import com.openjiuwen.studio.dsl.controller.workflow.ControllerWorkflowExecutor;
import com.openjiuwen.studio.dsl.controller.workflow.WorkflowRun;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionLlmDetector;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link ControllerMode} {@code _stream_task_loop} state machine against the Python oracle
 * {@code control_mode/control_mode.py}: START frame → plan → dispatch → execute → completion /
 * interrupt / handoff exits, terminate (7000+15000), task end (10000) and the max-iteration
 * end-workflow + ERROR path.
 *
 * @since 0.1.1
 */
class ControllerModeLoopTest {
    private static WorkflowConfig workflow(String name) {
        WorkflowConfig config = new WorkflowConfig();
        config.setConfigName(name);
        config.setWorkflowIr(Map.of("workflowId", "wf-" + name, "workflowName", name));
        return config;
    }

    private static ControllerConfig configWith(int maxIterations, String... generalNames) {
        ControllerConfig config = new ControllerConfig();
        config.setTaskId("task-1");
        config.setMaxIterations(maxIterations);
        for (String name : generalNames) {
            config.getWorkflows().add(workflow(name));
        }
        return config;
    }

    private static IntentDetectionLlmDetector.ModelInvoker classify(String json) {
        return messages -> json;
    }

    private static Map<String, Object> runtimeContext() {
        return Map.of("conversation_id", "conv-1",
                "agent_workflow_context", Map.of("workflow_req_params", Map.of()));
    }

    private static StreamData endFrame() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("node_type", "end");
        data.put("user_fields", Map.of());
        return new StreamData(0, "finish", data, "exec-1");
    }

    /**
     * Stub executor producing end frames (workflow completes normally).
     */
    private static final class StubExecutor implements ControllerWorkflowExecutor {
        private final List<Object> frames = new ArrayList<>();

        StubExecutor(StreamData... frames) {
            for (StreamData frame : frames) {
                this.frames.add(frame);
            }
        }

        @Override
        public WorkflowRun createRun(WorkflowContext context, String conversationId) {
            return new StubRun(frames);
        }

        @Override
        public WorkflowRun resumeRun(WorkflowContext context, String conversationId, Object checkpoint) {
            return new StubRun(frames);
        }
    }

    private static final class StubRun implements WorkflowRun {
        private final List<Object> frames;

        StubRun(List<Object> frames) {
            this.frames = frames;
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
            return Map.of();
        }

        @Override
        public void cleanup(boolean preserveState) {
            // no-op
        }
    }

    private static List<Object> drain(Iterator<Object> iterator) {
        List<Object> chunks = new ArrayList<>();
        while (iterator.hasNext()) {
            chunks.add(iterator.next());
        }
        return chunks;
    }

    @Test
    void happyPathStartsPlansExecutesAndEnds() {
        ContextManager cm = new ContextManager(configWith(5, "a"));
        StubExecutor executor = new StubExecutor(endFrame());
        ControllerMode mode = new ControllerMode(configWith(5, "a"), cm,
                classify("{\"class\": \"分类2\", \"reason\": \"x\"}"), executor);

        List<Object> frames = drain(mode.stream("帮我做A", Map.of("runtime_context", runtimeContext())));

        // 9000 START
        Object startFrame = frames.get(0);
        assertThat(startFrame).isInstanceOf(StreamData.class);
        if (startFrame instanceof StreamData streamData) {
            assertThat(streamData.getCode()).isEqualTo(9000);
        }
        // end frame from the stub executor passes through
        assertThat(frames).anyMatch(item -> item instanceof StreamData data
                && data.getCode() == 0 && "end".equals(
                        data.getData() instanceof Map<?, ?> m ? m.get("node_type") : null));
        // completion is consumed by the controller (Python parity — completion Messages are not
        // re-emitted; the WAITING_USER_INPUT default terminates the loop)
        // terminate exit: 7000 intermediate + 15000 interrupt
        assertThat(frames).anyMatch(item -> item instanceof StreamData data
                && data.getCode() == 7000);
        assertThat(frames).anyMatch(item -> item instanceof StreamData data
                && data.getCode() == 15000);
        assertThat(mode.isTerminate()).isTrue();
    }

    @Test
    void taskEndFrameEmittedWhenPlannerMarksTaskEnd() {
        ControllerConfig config = configWith(5, "a");
        ContextManager cm = new ContextManager(config);
        cm.markTaskEnd();
        StubExecutor executor = new StubExecutor(endFrame());
        ControllerMode mode = new ControllerMode(config, cm,
                classify("{\"class\": \"分类2\", \"reason\": \"x\"}"), executor);

        List<Object> frames = drain(mode.stream("结束吧", Map.of("runtime_context", runtimeContext())));

        // planner returns null + task_end → 10000 without 7000
        assertThat(frames).anyMatch(item -> item instanceof StreamData data
                && data.getCode() == 10000);
        assertThat(mode.isTaskEnd()).isTrue();
    }

    @Test
    void handoffTaskYields14000AndReturns() {
        ControllerConfig config = configWith(5, "a");
        AgentMetadata child = new AgentMetadata();
        child.setId("child-1");
        child.setName("子代理");
        child.setDescription("专门处理退款");
        config.getChildAgentsMetadata().add(child);
        ContextManager cm = new ContextManager(config);
        StubExecutor executor = new StubExecutor();
        ControllerMode mode = new ControllerMode(config, cm,
                classify("{\"class\": \"分类3\", \"reason\": \"退款\"}"), executor);

        List<Object> frames = drain(mode.stream("我要退款", Map.of("runtime_context", runtimeContext())));

        // 14000 handoff frame carrying the child agent envelope
        assertThat(frames).hasSize(2); // 9000 START + 14000 handoff
        Object handoffFrame = frames.get(1);
        assertThat(handoffFrame).isInstanceOf(StreamData.class);
        if (handoffFrame instanceof StreamData handoff) {
            assertThat(handoff.getCode()).isEqualTo(14000);
            Map<?, ?> data = (Map<?, ?>) handoff.getData();
            Map<?, ?> targetAgent = (Map<?, ?>) data.get("target_agent");
            assertThat(targetAgent.get("id")).isEqualTo("child-1");
        }
    }

    @Test
    void maxIterationsRunsEndWorkflowThenErrors() {
        ControllerConfig config = configWith(1, "a");
        // CONTINUE keeps the loop alive (default WAITING_USER_INPUT would terminate early)
        Object firstWorkflow = config.getWorkflows().get(0);
        assertThat(firstWorkflow).isInstanceOf(WorkflowConfig.class);
        if (firstWorkflow instanceof WorkflowConfig workflowConfig) {
            workflowConfig.setActionAfterCompletion(ActionAfterCompletionType.CONTINUE);
        }
        config.setEndWorkflow(workflow("end"));
        ContextManager cm = new ContextManager(config);
        StubExecutor executor = new StubExecutor(endFrame());
        ControllerMode mode = new ControllerMode(config, cm,
                classify("{\"class\": \"分类2\", \"reason\": \"x\"}"), executor);

        List<Object> frames = drain(mode.stream("帮我做A", Map.of("runtime_context", runtimeContext())));

        // ERROR(-1) + 10000 finish after end workflow executed
        assertThat(frames).anyMatch(item -> item instanceof StreamData data
                && data.getCode() == -1
                && data.getData() instanceof Map<?, ?> m
                && String.valueOf(m.get("message")).contains("最大迭代次数"));
        // Python parity: WORKFLOW_REACH_MAX_ITERATION = 101908 (status_code.py:693)
        assertThat(frames).anyMatch(item -> item instanceof StreamData data
                && data.getCode() == -1
                && data.getData() instanceof Map<?, ?> m
                && Integer.valueOf(101908).equals(m.get("code")));
        assertThat(frames).anyMatch(item -> item instanceof StreamData data
                && data.getCode() == 10000);
        assertThat(mode.isTaskEnd()).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void errorFrameCarriesBusinessCodeFromControllerExecutionException() {
        // llm=null → IntentionDetectModule 抛 WORKFLOW_INTENT_DETECTION_OUTPUT_ERROR(101093)
        // → ControllerPlanner 重抛 CONTROLLER_INTENT_DETECTION_ERROR(103104) → ERROR 帧透传业务码
        ControllerConfig config = configWith(5, "a");
        ControllerMode mode = new ControllerMode(config, new ContextManager(config), null,
                new StubExecutor(endFrame()));

        List<Object> frames = drain(mode.stream("hi", Map.of("runtime_context", runtimeContext())));

        StreamData error = frames.stream().filter(f -> f instanceof StreamData s && s.getCode() == -1)
                .map(StreamData.class::cast).findFirst().orElseThrow();
        Map<String, Object> errorData = (Map<String, Object>) error.getData();
        assertThat(errorData.get("code")).isEqualTo(103104);
        assertThat(errorData.get("message")).asString().contains("Error");
    }

    @Test
    @SuppressWarnings("unchecked")
    void errorFrameOmitsCodeKeyForPlainRuntimeException() {
        ControllerConfig config = configWith(5, "a");
        ControllerWorkflowExecutor boom = new ControllerWorkflowExecutor() {
            @Override
            public WorkflowRun createRun(WorkflowContext context, String conversationId) {
                throw new IllegalStateException("boom");
            }

            @Override
            public WorkflowRun resumeRun(WorkflowContext context, String conversationId, Object checkpoint) {
                throw new IllegalStateException("boom");
            }
        };
        ControllerMode mode = new ControllerMode(config, new ContextManager(config),
                classify("{\"class\": \"分类2\"}"), boom);

        List<Object> frames = drain(mode.stream("hi", Map.of("runtime_context", runtimeContext())));

        StreamData error = frames.stream().filter(f -> f instanceof StreamData s && s.getCode() == -1)
                .map(StreamData.class::cast).findFirst().orElseThrow();
        Map<String, Object> errorData = (Map<String, Object>) error.getData();
        // oracle else 分支只写 message/node_name,无 code 键(control_mode.py:176-184)
        assertThat(errorData).doesNotContainKey("code");
        assertThat(errorData.get("message")).asString().contains("控制器流式执行失败");
    }

    @Test
    void workflowMessageTaskYieldsMessageStream() {
        ControllerConfig config = configWith(5, "a");
        // TEXT global intent → 分类2 maps to it (buildIntentMappingsAndList assigns 分类2 to the
        // first global intent), producing a WORKFLOW_MESSAGE task with the fixed response
        config.getGlobalIntents().add(new GlobalIntentConfig(
                "打招呼", "intent-1", "用户打招呼", HandlerType.TEXT, "您好！很高兴为您服务", false,
                ActionAfterCompletionType.WAITING_USER_INPUT));
        ContextManager cm = new ContextManager(config);
        StubExecutor executor = new StubExecutor();
        ControllerMode mode = new ControllerMode(config, cm,
                classify("{\"class\": \"分类2\", \"reason\": \"x\"}"), executor);

        // TEXT global intent → WORKFLOW_MESSAGE task with fixed response
        List<Object> frames = drain(mode.stream("您好", Map.of("runtime_context", runtimeContext())));

        // 1206 partial + 5000 message end for the fixed response
        assertThat(frames).anyMatch(item -> item instanceof StreamData data
                && data.getCode() == 1206);
        assertThat(frames).anyMatch(item -> item instanceof StreamData data
                && data.getCode() == 5000);
    }

    @Test
    void interruptedWorkflowRestoredAfterNextWorkflowCompletes() {
        ControllerConfig config = configWith(5, "a", "b");
        // b 完成后循环须继续才能进入下一轮 planner 的队列排空——默认 WAITING_USER_INPUT
        // 在 b 完成即 terminate（与 oracle 一致直接返回），故 b 置 CONTINUE
        Object secondWorkflow = config.getWorkflows().get(1);
        assertThat(secondWorkflow).isInstanceOf(WorkflowConfig.class);
        if (secondWorkflow instanceof WorkflowConfig workflowConfig) {
            workflowConfig.setActionAfterCompletion(ActionAfterCompletionType.CONTINUE);
        }
        java.util.concurrent.atomic.AtomicReference<String> classification =
                new java.util.concurrent.atomic.AtomicReference<>("{\"class\": \"分类2\"}"); // → a
        IntentDetectionLlmDetector.ModelInvoker llm = messages -> classification.get();
        // 第一轮:a 中断(questioner 帧)→ markTaskPending;第二轮:先路由 b 完成,再从队列恢复 a。
        // FrameView(StreamData 载荷)只认 data 顶层的 node_type —— questioner + need_reply;
        // enrichFrame 会往 data 写 workflow_id/workflow_name,须用可变 map(同 endFrame)
        Map<String, Object> questionerData = new LinkedHashMap<>();
        questionerData.put("node_type", "questioner");
        questionerData.put("need_reply", true);
        ControllerWorkflowExecutor execA = new StubExecutor(new StreamData(-1, "fail",
                questionerData, "exec-a"));
        ControllerWorkflowExecutor execB = new StubExecutor(endFrame());
        ControllerWorkflowExecutor routed = new ControllerWorkflowExecutor() {
            @Override
            public WorkflowRun createRun(WorkflowContext c, String id) {
                return "a".equals(c.getWorkflowName()) ? execA.createRun(c, id) : execB.createRun(c, id);
            }

            @Override
            public WorkflowRun resumeRun(WorkflowContext c, String id, Object ck) {
                return execB.resumeRun(c, id, ck); // 恢复轮由 b 的 endFrame 收尾
            }
        };
        ContextManager cm = new ContextManager(config);
        ControllerMode mode = new ControllerMode(config, cm, llm, routed);
        drain(mode.stream("查 a", Map.of("runtime_context", runtimeContext())));
        assertThat(mode.isTerminate()).isTrue(); // a 被 questioner 中断
        assertThat(cm.getWorkflowStatus("wf-a", WorkflowType.GENERAL)).contains(WorkflowStatus.INTERRUPTED);

        classification.set("{\"class\": \"分类3\"}"); // → b
        List<Object> round2 = drain(mode.stream("查 b", Map.of("runtime_context", runtimeContext())));
        // b 完成后(WORKFLOW_COMPLETION),planner 对 completion 返回空 → 队列排空弹出 a 恢复执行
        assertThat(cm.getWorkflowStatus("wf-a", WorkflowType.GENERAL)).contains(WorkflowStatus.COMPLETED);
        assertThat(cm.getWorkflowStatus("wf-b", WorkflowType.GENERAL)).contains(WorkflowStatus.COMPLETED);
        assertThat(round2).isNotEmpty();
    }

    @Test
    void completedWorkflowReRequestRunsAgainOnSameMode() {
        ControllerConfig config = configWith(5, "a");
        ContextManager cm = new ContextManager(config);
        java.util.concurrent.atomic.AtomicInteger runCount = new java.util.concurrent.atomic.AtomicInteger();
        ControllerWorkflowExecutor counting = new ControllerWorkflowExecutor() {
            @Override
            public WorkflowRun createRun(WorkflowContext c, String id) {
                runCount.incrementAndGet();
                return new StubExecutor(endFrame()).createRun(c, id);
            }

            @Override
            public WorkflowRun resumeRun(WorkflowContext c, String id, Object ck) {
                return new StubExecutor(endFrame()).resumeRun(c, id, ck);
            }
        };
        ControllerMode mode = new ControllerMode(config, cm,
                classify("{\"class\": \"分类2\", \"reason\": \"x\"}"), counting);

        drain(mode.stream("帮我做A", Map.of("runtime_context", runtimeContext())));
        assertThat(runCount.get()).isEqualTo(1); // 首轮执行一次
        assertThat(cm.getWorkflowStatus("wf-a", WorkflowType.GENERAL)).contains(WorkflowStatus.COMPLETED);

        // 同一实例上重请求已 COMPLETED 的 workflow:TaskQueue 的 completed-dedup 会丢弃
        // planner 的新任务(reQueueExistingTask 对 COMPLETED 直接跳过)——必须回退 planner
        // 产出照常再跑(oracle add_task append 后照常执行),而不是只剩 7000 帧的静默空转
        List<Object> round2 = drain(mode.stream("再做一次", Map.of("runtime_context", runtimeContext())));
        assertThat(runCount.get()).isEqualTo(2); // 第二轮真正再次派发执行
        assertThat(round2).anyMatch(item -> item instanceof StreamData data
                && data.getCode() == 0 && "end".equals(
                        data.getData() instanceof Map<?, ?> m ? m.get("node_type") : null));
    }

    @Test
    void missingParamsSecondRoundAnswerConsumedViaQuestioner() {
        // #440: TaskDispatcher 把参数提取 questioner 接进 WorkflowHandler 后,第二轮同会话
        // 答案经 history pass 提取写入 workflow_req_params.global_variables,stillMissing 清空,
        // 工作流真正启动到 end,而不是重复同一条 CONTROLLER_ASK 追问。
        ControllerConfig config = configWith(5, "a");
        Object first = config.getWorkflows().get(0);
        assertThat(first).isInstanceOf(WorkflowConfig.class);
        if (first instanceof WorkflowConfig wf) {
            Map<String, Object> ir = new LinkedHashMap<>(StartNodeIrFixtures.startNodeIr("card_no"));
            ir.put("workflowId", "wf-a");
            ir.put("workflowName", "a");
            wf.setWorkflowIr(ir);
        }
        // 同一 invoker 服务意图识别(system=识别意图)与参数提取(system=参数提取):
        // history pass 的 prompt 含 "对话：",按对话里是否出现答案分流。
        IntentDetectionLlmDetector.ModelInvoker llm = messages -> {
            Object system = messages.isEmpty() ? null : messages.get(0).getContent();
            if (String.valueOf(system).contains("参数提取")) {
                StringBuilder userText = new StringBuilder();
                for (int i = 1; i < messages.size(); i++) {
                    userText.append(messages.get(i).getContent());
                }
                return userText.indexOf("6222-0001") >= 0
                        ? "{\"card_no\": \"6222-0001\"}" : "{}";
            }
            return "{\"class\": \"分类2\", \"reason\": \"x\"}"; // 意图 → a
        };
        ContextManager cm = new ContextManager(config);
        ControllerMode mode = new ControllerMode(config, cm, llm, new StubExecutor(endFrame()));

        // 第一轮:card_no 缺失 → CONTROLLER_ASK 追问(1206 问题帧),无 end 帧
        List<Object> round1 = drain(mode.stream("帮我做A", Map.of("runtime_context", runtimeContext())));
        assertThat(round1).anyMatch(item -> item instanceof StreamData data
                && data.getCode() == 1206);
        assertThat(round1).noneMatch(item -> item instanceof StreamData data
                && data.getCode() == 0 && "end".equals(
                        data.getData() instanceof Map<?, ?> m ? m.get("node_type") : null));
        assertThat(mode.isTerminate()).isTrue();

        // 第二轮:同会话补答案 → 提取落库 → 不再追问,工作流执行到 end
        List<Object> round2 = drain(mode.stream("6222-0001", Map.of("runtime_context", runtimeContext())));
        assertThat(round2).noneMatch(item -> item instanceof StreamData data
                && data.getCode() == 1206);
        assertThat(round2).anyMatch(item -> item instanceof StreamData data
                && data.getCode() == 0 && "end".equals(
                        data.getData() instanceof Map<?, ?> m ? m.get("node_type") : null));
        assertThat(cm.getWorkflowStatus("wf-a", WorkflowType.GENERAL))
                .contains(WorkflowStatus.COMPLETED);
        // 提取结果须写入 stillMissing 过滤器读取的 workflow_req_params.global_variables
        Object reqParams = cm.getGlobalVariables(
                com.openjiuwen.studio.dsl.controller.common.WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY,
                Map.of());
        assertThat(reqParams).isInstanceOf(Map.class);
        Object globalVariables = ((Map<?, ?>) reqParams).get("global_variables");
        assertThat(globalVariables).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) globalVariables).get("card_no")).isEqualTo("6222-0001");
    }
}

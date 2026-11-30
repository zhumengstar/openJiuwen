/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.member;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.config.AgentMetadata;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.WorkflowConfig;
import com.openjiuwen.studio.dsl.controller.workflow.WorkflowGraphControllerWorkflowExecutor;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionLlmDetector;
import com.openjiuwen.studio.dsl.multiagent.HierarchicalAgentGroup;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.config.GroupSettings;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowQuestionerNode;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Integration of the controller agent as a {@code HierarchicalAgentGroup} member (FEAT-031 §5):
 * handoff (14000 → control-agent target selection), interrupt (15000 → LIFO resume on restart)
 * and member-state round trip through {@code AgentGroupState.toDict/fromDict}.
 *
 * <p>The member's workflow executor is a hand-written {@code Workflow} graph (start →
 * questioner → end) run by the module's graph executor
 * ({@link WorkflowGraphControllerWorkflowExecutor}) — §4 IR assembly is explicitly out of this
 * slice's scope.</p>
 *
 * @since 0.1.1
 */
class ControllerMemberAgentGroupIntegrationTest {
    private static final String MAIN_ID = "main-controller";
    private static final String CHILD_ID = "child-1";

    private static IntentDetectionLlmDetector.ModelInvoker classifier(String json) {
        return messages -> json;
    }

    /**
     * Controller config: one GENERAL workflow {@code qa} (分类2) + one child agent (分类3 → handoff).
     * The workflow's action-after-completion is CONTINUE so a completed resume finishes with
     * FINISH instead of interrupting again.
     *
     * @param taskId 任务ID
     * @return 控制器配置
     */
    private static ControllerConfig controllerConfig(String taskId) {
        ControllerConfig config = new ControllerConfig();
        config.setTaskId(taskId);
        config.setMaxIterations(5);
        WorkflowConfig qa = new WorkflowConfig();
        qa.setConfigName("qa");
        qa.setWorkflowIr(Map.of("workflowId", "wf-qa", "workflowName", "qa"));
        qa.setActionAfterCompletion(ActionAfterCompletionType.CONTINUE);
        config.getWorkflows().add(qa);
        AgentMetadata child = new AgentMetadata();
        child.setId(CHILD_ID);
        child.setName("子代理");
        child.setDescription("专门处理退款");
        config.getChildAgentsMetadata().add(child);
        return config;
    }

    /**
     * Core 0.1.16 start-schema convention (IR parity, see
     * {@code IrStartInputsSchemaParityTest}): {@code "${query}"}-style refs are resolved
     * against the <em>top-level</em> keys of the committed stream inputs.
     *
     * @return 起始节点输入 schema
     */
    private static Map<String, Object> startSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("query", "${query}");
        schema.put("sys", "${sys}");
        schema.put("global_variables", "${global_variables}");
        return schema;
    }

    /**
     * start → q(questioner) → end —— 原链执行器节点形态的图等价物
     *
     * @return questioner 节点图
     */
    private static Workflow questionerGraph() {
        Workflow wf = new Workflow();
        wf.setStartComp("start", FlowStartNode.fromConfigs("start", Map.of()), startSchema(), null);
        wf.addWorkflowComp("q", FlowQuestionerNode.fromConfigs("q", Map.of(
                "questionContent", "请输入姓名", "extractFieldsFromResponse", false)), Map.of(), null);
        wf.setEndComp("end", FlowEndNode.fromConfigs("end",
                Map.of("responseTemplate", "你好 {{USER_RESPONSE}}")), Map.of(), null);
        wf.addConnection("start", "q");
        wf.addConnection("q", "end");
        return wf;
    }

    /**
     * Minimal member running the controller agent — workflow graph: start → questioner → end.
     * The questioner hangs without a {@code USER_RESPONSE}; the resume injects the reply via
     * {@code inputs.raw_inputs} (WorkflowHandler resume parity).
     *
     * @param config    控制器配置
     * @param classJson 意图分类器返回的 JSON
     * @return 控制器成员实例
     */
    private static ControllerMemberAgent controllerMember(ControllerConfig config, String classJson) {
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> questionerGraph(), new AgentGroupSession("conv-member-int"));
        return new ControllerMemberAgent(
                new com.openjiuwen.studio.dsl.controller.ControllerAgent(config, executor,
                        classifier(classJson)));
    }

    /**
     * Minimal child member: echoes the query and finishes (control loop terminates).
     *
     * @return 子成员实例
     */
    private static MemberAgent scriptedChild() {
        return new MemberAgent() {
            @Override
            public Iterator<Object> astream(Map<String, Object> message, AgentGroupSession session) {
                Object inputs = message == null ? null : message.get("inputs");
                String query = inputs instanceof Map<?, ?> map && map.get("query") != null
                        ? String.valueOf(map.get("query")) : String.valueOf(inputs);
                return List.<Object>of(
                        new StreamData(1000, "success", "child 处理: " + query, ""),
                        new StreamData(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue(), "finish", Map.of(), ""))
                        .iterator();
            }

            @Override
            public Object getState() {
                return Map.of();
            }

            @Override
            public void loadState(Object state) {
                // no-op
            }
        };
    }

    private static HierarchicalAgentGroup group(ControllerConfig config, boolean handoff, String classJson) {
        AgentConfig main = AgentConfig.builder()
                .id(MAIN_ID)
                .factory(cfg -> controllerMember(config, classJson))
                .build();
        AgentGroupConfig.Builder builder = AgentGroupConfig.builder()
                .groupId("g-controller")
                .groupName("controller-member-demo")
                .mainAgent(main)
                .agents(List.of(main))
                .groupSettings(GroupSettings.defaults())
                .maxAgentCalls(10);
        if (handoff) {
            AgentConfig child = AgentConfig.builder()
                    .id(CHILD_ID)
                    .factory(cfg -> scriptedChild())
                    .build();
            builder.agents(List.of(main, child));
        }
        return new HierarchicalAgentGroup(builder.build());
    }

    private static List<Object> drain(Iterator<Object> frames) {
        List<Object> drained = new ArrayList<>();
        while (frames.hasNext()) {
            drained.add(frames.next());
        }
        return drained;
    }

    private static StreamData frame(Object chunk) {
        if (chunk instanceof StreamData streamData) {
            return streamData;
        }
        throw new IllegalArgumentException("chunk 不是 StreamData: " + chunk);
    }

    @Test
    void handoffFromControllerMemberTransfersToChild() {
        // 分类3 → child-1: the controller planner emits the 14000 handoff frame; the control
        // agent selects child-1, which finishes the task. The 9000 START frame is a regular
        // STREAM chunk and passes through.
        HierarchicalAgentGroup group = group(controllerConfig("task-handoff"), true,
                "{\"class\": \"分类3\", \"reason\": \"退款\"}");
        group.start();

        List<Object> frames = drain(group.astream(Map.of("query", "我要退款"), null));

        assertThat(frames).hasSize(3);
        assertThat(frame(frames.get(0)).getCode()).isEqualTo(9000);
        assertThat(frame(frames.get(1)).getCode()).isEqualTo(1000);
        assertThat(String.valueOf(frame(frames.get(1)).getData())).contains("child 处理");
        assertThat(frame(frames.get(2)).getCode())
                .isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        assertThat(group.isTaskEnd()).isTrue();
        assertThat(group.isRunning()).isFalse();
    }

    @Test
    void interruptHangsAndLifoResumeCompletes() {
        // first group: 分类2 → workflow qa → the questioner hangs → controller_interrupt →
        // QUESTIONER_ASK → terminate → 7000 intermediate + 15000 interrupt; the group saves
        // state and ends the stream (9000 START + 7000 pass through)
        HierarchicalAgentGroup first = group(controllerConfig("task-interrupt"), false,
                "{\"class\": \"分类2\", \"reason\": \"x\"}");
        first.start();
        List<Object> frames = drain(first.astream(Map.of("query", "你好"), null));
        // 9000 START + 7000 intermediate pass through; the 15000 interrupt stays
        // control-internal (the group saves state and ends the stream)
        assertThat(frames).anyMatch(f -> frame(f).getCode() == 9000);
        assertThat(frames).anyMatch(f -> frame(f).getCode()
                == StreamCode.CONTROLLER_INTERMEDIATE_MESSAGE.getValue());
        assertThat(first.isRunning()).isFalse();

        AgentGroupState saved = first.getState();
        assertThat(saved.getInterruptedAgents()).containsExactly(MAIN_ID);

        // restart with the saved state → LIFO resumes the controller member; the user reply is
        // injected as raw_inputs → questioner finishes → workflow_end → completion (CONTINUE)
        // → planner marks task end → FINISH
        HierarchicalAgentGroup resumed = group(controllerConfig("task-interrupt"), false,
                "{\"class\": \"分类2\", \"reason\": \"x\"}");
        resumed.start(saved);
        List<Object> resumedFrames = drain(resumed.astream(
                Map.of("query", "张三", "runtime_context", Map.of(
                        "conversation_id", "conv-1", "agent_workflow_context", Map.of())), null));

        // 9000 START + 12000 resume frame + message_end/workflow_end frames + 10000 FINISH
        assertThat(resumedFrames).anyMatch(f -> frame(f).getCode() == 9000);
        assertThat(resumedFrames).anyMatch(f -> frame(f).getCode() == 12000);
        assertThat(resumedFrames).anyMatch(f -> frame(f).getCode()
                == StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        assertThat(resumed.isTaskEnd()).isTrue();
    }

    @Test
    void memberStateRoundTripsThroughGroupStateDict() {
        HierarchicalAgentGroup group = group(controllerConfig("task-state"), false,
                "{\"class\": \"分类2\", \"reason\": \"x\"}");
        group.start();
        drain(group.astream(Map.of("query", "你好"), null));
        AgentGroupState saved = group.getState();

        Map<String, Object> dict = saved.toDict();
        AgentGroupState restored = AgentGroupState.fromDict(dict);
        assertThat(restored.getInterruptedAgents()).containsExactly(MAIN_ID);
        assertThat(restored.getRunState().getMembersState()).containsKey(MAIN_ID);
        assertThat(restored.getRunState().getMembersState().get(MAIN_ID))
                .isInstanceOf(Map.class);
    }
}

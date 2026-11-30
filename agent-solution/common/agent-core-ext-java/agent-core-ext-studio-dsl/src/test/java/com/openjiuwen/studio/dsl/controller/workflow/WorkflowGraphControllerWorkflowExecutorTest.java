/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.graph.Executable;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.workflow.ComponentComposable;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.context.WorkflowStatus;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowExceptionNode;
import com.openjiuwen.studio.dsl.nodes.FlowMessageNode;
import com.openjiuwen.studio.dsl.nodes.FlowQuestionerNode;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 图执行器单测（FEAT-031 §5）：完成/挂起/空图/raw_output 帧合成、失败面（节点异常/ERROR
 * chunk 抛回宿主）、resume 回复注入、cleanup、null session、空载荷答案回退。
 *
 * @since 2026-09-22
 */
class WorkflowGraphControllerWorkflowExecutorTest {
    private static WorkflowContext context(String workflowId) {
        return new WorkflowContext(workflowId, workflowId, "desc", WorkflowStatus.RUNNING,
                null, null, Map.of(), ActionAfterCompletionType.CONTINUE, null,
                WorkflowType.GENERAL, workflowId, null, null);
    }

    /**
     * Core 0.1.16 start-schema convention (IR parity, see
     * {@code IrStartInputsSchemaParityTest}): {@code "${query}"}-style refs are resolved
     * against the <em>top-level</em> keys of the committed stream inputs.
     *
     * @return start component input schema (query / sys / global_variables)
     */
    private static Map<String, Object> startSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("query", "${query}");
        schema.put("sys", "${sys}");
        schema.put("global_variables", "${global_variables}");
        return schema;
    }

    /**
     * start → msg1(模板含 query) → end({{result}}) —— scripted 完成路径
     *
     * @return scripted 完成路径测试图
     */
    private static Workflow messageGraph() {
        Workflow wf = new Workflow();
        wf.setStartComp("start", FlowStartNode.fromConfigs("start", Map.of()), startSchema(), null);
        wf.addWorkflowComp("msg1", FlowMessageNode.fromConfigs("msg1",
                Map.of("template", "你好 {{query}}")),
                Map.of("userFields", Map.of("query", "${start.systemFields.query}")), null);
        wf.setEndComp("end", FlowEndNode.fromConfigs("end",
                Map.of("responseTemplate", "{{result}}")),
                Map.of("userFields", Map.of("result", "${msg1.result}")), null);
        wf.addConnection("start", "msg1");
        wf.addConnection("msg1", "end");
        return wf;
    }

    /**
     * start → msg1(固定模板) → end(空 answer) —— message_outputs 回退路径
     *
     * @return 仅 message 节点产出用户可见答案的测试图
     */
    private static Workflow messageOnlyGraph() {
        Workflow wf = new Workflow();
        wf.setStartComp("start", FlowStartNode.fromConfigs("start", Map.of()), startSchema(), null);
        wf.addWorkflowComp(
                "msg1",
                FlowMessageNode.fromConfigs("msg1", Map.of("template", "转账结束")),
                Map.of(),
                null);
        wf.setEndComp(
                "end",
                FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "")),
                Map.of("userFields", Map.of()),
                null);
        wf.addConnection("start", "msg1");
        wf.addConnection("msg1", "end");
        return wf;
    }

    /**
     * start → ask(questioner) → end —— 挂起路径
     *
     * @return 挂起路径测试图
     */
    private static Workflow questionerGraph() {
        Workflow wf = new Workflow();
        wf.setStartComp("start", FlowStartNode.fromConfigs("start", Map.of()), startSchema(), null);
        wf.addWorkflowComp("ask", FlowQuestionerNode.fromConfigs("ask", Map.of(
                "questionContent", "请问您计划哪天入住，住几晚？",
                "extractFieldsFromResponse", false)), Map.of(), null);
        wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{result}}")),
                Map.of(), null);
        wf.addConnection("start", "ask");
        wf.addConnection("ask", "end");
        return wf;
    }

    /**
     * start → end —— 空 answer 完成路径
     *
     * @return 空 answer 完成路径测试图
     */
    private static Workflow emptyGraph() {
        Workflow wf = new Workflow();
        wf.setStartComp("start", FlowStartNode.fromConfigs("start", Map.of()), startSchema(), null);
        wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{answer}}")),
                Map.of("userFields", Map.of("answer", "${answer}")), null);
        wf.addConnection("start", "end");
        return wf;
    }

    /**
     * start → boom(exception node) → end —— 节点抛异常路径（链执行器同构失败面）
     *
     * @return 节点抛异常路径测试图
     */
    private static Workflow exceptionGraph() {
        Workflow wf = new Workflow();
        wf.setStartComp("start", FlowStartNode.fromConfigs("start", Map.of()), startSchema(), null);
        wf.addWorkflowComp("boom", FlowExceptionNode.fromConfigs("boom", Map.of()), Map.of(), null);
        wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{result}}")),
                Map.of(), null);
        wf.addConnection("start", "boom");
        wf.addConnection("boom", "end");
        return wf;
    }

    /**
     * start → boom(写 ERROR chunk 的自定义组件) → end —— ERROR chunk 失败路径
     *
     * @return ERROR chunk 失败路径测试图
     */
    private static Workflow errorChunkGraph() {
        Workflow wf = new Workflow();
        wf.setStartComp("start", FlowStartNode.fromConfigs("start", Map.of()), startSchema(), null);
        wf.addWorkflowComp("boom", new ComponentComposable() {
            @Override
            public Executable<?, ?> toExecutable() {
                return new Executable<>() {
                    @Override
                    public Object onInvoke(Object input, BaseSession session, Object... args) {
                        session.streamWriterManager().getOutputWriter()
                                .write(new OutputSchema("error", 0, "boom payload"));
                        return Map.of("result", "x");
                    }
                };
            }
        }, Map.of(), null);
        wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{result}}")),
                Map.of(), null);
        wf.addConnection("start", "boom");
        wf.addConnection("boom", "end");
        return wf;
    }

    private static Map<String, Object> mapFrame(Object item) {
        return (Map<String, Object>) item;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> frameData(Object item) {
        return (Map<String, Object>) mapFrame(item).get("data");
    }

    private static List<Object> drain(Iterator<Object> frames) {
        List<Object> out = new ArrayList<>();
        while (frames.hasNext()) {
            out.add(frames.next());
        }
        return out;
    }

    @Test
    void finishGraphEmitsMessageEndAndWorkflowEndFrames() {
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> messageGraph(), new com.openjiuwen.core.session.AgentSession("conv-finish", null, null));
        WorkflowRun run = executor.createRun(context("wf-message"), "conv-finish");

        List<Object> frames = drain(run.astream(Map.of("query", "张三")));

        assertThat(frames).hasSize(2);
        assertThat(mapFrame(frames.get(0)).get("type")).isEqualTo("message_end");
        // 模板渲染了 query —— 答案非空（对应链测试 W15 非空断言，防输出静默丢失）
        assertThat(String.valueOf(frameData(frames.get(0)).get("answer"))).contains("张三");
        assertThat(mapFrame(frames.get(1)).get("type")).isEqualTo("workflow_end");
        assertThat(frameData(frames.get(1))).containsKey("user_fields");
        assertThat(run.getExecuteStatus()).isEqualTo("finished");
        assertThat(run.getWorkflowState()).isNull();
    }

    @Test
    void messageNodeOutputSurfacesWhenEndAnswerEmpty() {
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> messageOnlyGraph(), new com.openjiuwen.core.session.AgentSession("conv-msg-only", null, null));
        WorkflowRun run = executor.createRun(context("wf-msg-only"), "conv-msg-only");

        List<Object> frames = drain(run.astream(Map.of("query", "hi")));

        assertThat(frames).hasSize(2);
        assertThat(String.valueOf(frameData(frames.get(0)).get("answer")))
                .as("Python message_outputs surfaces when the IR end answer is empty")
                .isEqualTo("转账结束");
    }

    @Test
    void questionerHangEmitsControllerInterruptAndCheckpoint() {
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> questionerGraph(), new com.openjiuwen.core.session.AgentSession("conv-hang", null, null));
        WorkflowRun run = executor.createRun(context("wf-hotel"), "conv-hang");

        List<Object> frames = drain(run.astream(Map.of("query", "帮我订酒店")));

        assertThat(frames).isNotEmpty();
        // 中断信号帧必须是最后一帧（前面可能透传 partial_content 帧）
        Map<String, Object> interrupt = mapFrame(frames.get(frames.size() - 1));
        assertThat(interrupt.get("type")).isEqualTo("controller_interrupt");
        Map<String, Object> interruptData = frameData(frames.get(frames.size() - 1));
        assertThat(interruptData.get("question")).isEqualTo("请问您计划哪天入住，住几晚？");
        assertThat(interruptData.get("node_id")).isEqualTo("ask");
        assertThat(interruptData.get("node_type")).isEqualTo("questioner");
        assertThat(run.getExecuteStatus()).isEqualTo("interrupted");
        assertThat(run.getWorkflowState()).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> checkpoint = (Map<String, Object>) run.getWorkflowState();
        assertThat(checkpoint.get("question")).isEqualTo("请问您计划哪天入住，住几晚？");
        assertThat(checkpoint.get("nodeId")).isEqualTo("ask");
    }

    @Test
    void emptyGraphEmitsEmptyMessageEndAndWorkflowEnd() {
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> emptyGraph(), null);
        WorkflowRun run = executor.createRun(context("wf-empty"), "conv-empty");

        List<Object> frames = drain(run.astream(Map.of("query", "x")));

        assertThat(frames).hasSize(2);
        assertThat(mapFrame(frames.get(0)).get("type")).isEqualTo("message_end");
        assertThat(run.getExecuteStatus()).isEqualTo("finished");
    }

    @Test
    void rawOutputFallbackSurfacesAsAnswer() {
        // Studio LLM 节点输出 id 是 raw_output —— 执行器必须把它作为最终答案（answer → result → raw_output 回退链）
        Workflow wf = new Workflow();
        wf.setStartComp("start", FlowStartNode.fromConfigs("start", Map.of()), startSchema(), null);
        wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{raw_output}}")),
                Map.of("userFields", Map.of("raw_output", "${raw_output}")), null);
        wf.addConnection("start", "end");
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> wf, new com.openjiuwen.core.session.AgentSession("conv-raw", null, null));
        WorkflowRun run = executor.createRun(context("wf-raw"), "conv-raw");

        List<Object> frames = drain(run.astream(Map.of("query", "hi",
                "userFields", Map.of("raw_output", "raw-output 内容"))));

        assertThat(frames).hasSize(2);
        assertThat(String.valueOf(frameData(frames.get(0)).get("answer"))).isEqualTo("raw-output 内容");
    }

    @Test
    void resumeInjectsUserReplyAndFinishes() {
        // 中断恢复 = 重放图执行 + 回复注入（链路径 USER_RESPONSE 注入的图执行等价物）
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> questionerGraph(), new com.openjiuwen.core.session.AgentSession("conv-resume", null, null));
        WorkflowRun run = executor.createRun(context("wf-hotel"), "conv-resume");
        List<Object> first = drain(run.astream(Map.of("query", "帮我订酒店")));
        assertThat(first).isNotEmpty();
        assertThat(run.getExecuteStatus()).isEqualTo("interrupted");
        Object checkpoint = run.getWorkflowState();
        assertThat(checkpoint).isNotNull();

        WorkflowRun resumed = executor.resumeRun(context("wf-hotel"), "conv-resume", checkpoint);
        List<Object> second = drain(resumed.astream(Map.of(
                "query", "下周三入住，住两晚",
                "inputs", Map.of("raw_inputs", "下周三入住，住两晚"))));

        assertThat(second).hasSize(2);
        assertThat(mapFrame(second.get(0)).get("type")).isEqualTo("message_end");
        assertThat(run.getExecuteStatus()).isEqualTo("interrupted"); // 第一轮状态不被第二轮污染
        assertThat(resumed.getExecuteStatus()).isEqualTo("finished");
        assertThat(resumed.getWorkflowState()).isNull();
    }

    @Test
    void cleanupWithoutPreserveDropsCheckpoint() {
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> questionerGraph(), new com.openjiuwen.core.session.AgentSession("conv-clean", null, null));
        WorkflowRun run = executor.createRun(context("wf-hotel"), "conv-clean");
        drain(run.astream(Map.of("query", "帮我订酒店")));
        assertThat(run.getWorkflowState()).isNotNull();

        run.cleanup(false);

        assertThat(run.getWorkflowState()).isNull();
        assertThat(run.getExecuteStatus()).isEqualTo("interrupted");
    }

    @Test
    void nullSessionRunsStandaloneWorkflowSession() {
        // adapterStreamAllowsNullSession 的图执行面：null session 走独立 workflow session
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> messageGraph(), null);
        WorkflowRun run = executor.createRun(context("wf-message"), "conv-null");

        List<Object> frames = drain(run.astream(Map.of("query", "张三")));

        assertThat(frames).hasSize(2);
        assertThat(run.getExecuteStatus()).isEqualTo("finished");
    }

    @Test
    void runtimeContextIsEmptyMap() {
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> messageGraph(), new com.openjiuwen.core.session.AgentSession("conv-ctx", null, null));
        WorkflowRun run = executor.createRun(context("wf-message"), "conv-ctx");
        assertThat(run.getRuntimeContext()).isEmpty();
    }

    @Test
    void nodeExceptionPropagatesToHostInsteadOfSilentFrames() {
        // 链执行器同构失败面（spec §5）：节点异常不得被吞成静默空帧 —— 抛回宿主
        // （ControllerMode.stream 的 catch 合成 ERROR 帧「控制器流式执行失败」），executeStatus=error
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> exceptionGraph(), new com.openjiuwen.core.session.AgentSession("conv-exc", null, null));
        WorkflowRun run = executor.createRun(context("wf-exc"), "conv-exc");

        assertThatThrownBy(() -> drain(run.astream(Map.of("query", "x"))))
                .isInstanceOf(RuntimeException.class);

        assertThat(run.getExecuteStatus()).isEqualTo("error");
    }

    @Test
    void errorChunkPropagatesToHostInsteadOfSilentFrames() {
        // spec §5：ERROR chunk 等价于节点执行失败 —— 置 executeStatus=error 并把载荷抛回宿主
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> errorChunkGraph(), new com.openjiuwen.core.session.AgentSession("conv-err", null, null));
        WorkflowRun run = executor.createRun(context("wf-err"), "conv-err");

        assertThatThrownBy(() -> drain(run.astream(Map.of("query", "x"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("workflow ERROR chunk")
                .hasMessageContaining("boom payload");

        assertThat(run.getExecuteStatus()).isEqualTo("error");
    }

    @Test
    void resolveEndUserFieldsPrefersFinalPayloadUserFields() {
        // workflow_final 携带 userFields 时优先（isStreamOut 回退不生效）
        Map<String, Object> finalPayload = Map.of("userFields", Map.of("answer", "final 答案"));
        Map<String, Object> streamedEnd = Map.of("answer", "streamed 答案",
                "userFields", Map.of("answer", "streamed 答案"));

        Map<String, Object> uf = WorkflowGraphControllerWorkflowExecutor
                .resolveEndUserFields(finalPayload, streamedEnd);

        assertThat(uf.get("answer")).isEqualTo("final 答案");
    }

    @Test
    void resolveEndUserFieldsFallsBackToStreamedEndWhenFinalPayloadEmpty() {
        // IR isStreamOut 路径（2026-09-22 e2e 实测契约）：workflow_final 的 userFields 为空时，
        // 取流式 end 信封（{type:workflow_end, data:{answer, userFields, ...}}）的 userFields
        Map<String, Object> finalPayload = Map.of("userFields", Map.of());
        Map<String, Object> streamedEnd = Map.of("answer", "streamed 答案",
                "userFields", Map.of("answer", "streamed 答案"));

        Map<String, Object> uf = WorkflowGraphControllerWorkflowExecutor
                .resolveEndUserFields(finalPayload, streamedEnd);

        assertThat(uf.get("answer")).isEqualTo("streamed 答案");
    }

    @Test
    void resolveEndUserFieldsWithNullStreamedEndStaysEmpty() {
        // 无回退来源时不炸、保持空 —— 与 astream 内联时代的守卫语义一致
        Map<String, Object> uf = WorkflowGraphControllerWorkflowExecutor
                .resolveEndUserFields(Map.of("userFields", Map.of()), null);

        assertThat(uf).isEmpty();
    }
}

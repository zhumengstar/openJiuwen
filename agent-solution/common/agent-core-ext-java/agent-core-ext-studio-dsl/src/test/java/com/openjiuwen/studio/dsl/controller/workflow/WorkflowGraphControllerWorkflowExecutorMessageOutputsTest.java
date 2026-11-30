/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.context.WorkflowStatus;
import com.openjiuwen.studio.dsl.flowmessage.FlowMessageEngine;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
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
 * {@code message_outputs} 进程级镜像的生命周期回归：一轮图执行结束后（成功且答案非空、
 * 成功且答案取镜像兜底、挂起中断、异常失败）都必须释放，不能驻留到该会话下次运行。
 *
 * <p>镜像由 {@code jiuwen.message} 节点的 invoke 写入；答案非空时
 * {@code lastMessageOutputAnswer} 不会 drain 它，旧实现因此只在下次 astream 开头才清理。</p>
 *
 * @since 0.1.3
 */
class WorkflowGraphControllerWorkflowExecutorMessageOutputsTest {
    /** Records the workflow session id so the test can inspect the process-level mirror. */
    private static final class SessionCapture extends WorkflowComponent {
        private String sessionId;

        @Override
        public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
            sessionId = session.getSessionId();
            return Map.of();
        }

        private String sessionId() {
            return sessionId;
        }
    }

    /** Fails the graph run after the message node already mirrored its output. */
    private static final class FailingComponent extends WorkflowComponent {
        @Override
        public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
            throw new IllegalStateException("boom");
        }
    }

    private static WorkflowContext context(String workflowId) {
        return new WorkflowContext(workflowId, workflowId, "desc", WorkflowStatus.RUNNING,
                null, null, Map.of(), ActionAfterCompletionType.CONTINUE, null,
                WorkflowType.GENERAL, workflowId, null, null);
    }

    private static Map<String, Object> startSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("query", "${query}");
        schema.put("sys", "${sys}");
        schema.put("global_variables", "${global_variables}");
        return schema;
    }

    private static Workflow workflow(String mode, SessionCapture capture) {
        Workflow wf = new Workflow();
        wf.setStartComp("start", FlowStartNode.fromConfigs("start", Map.of()), startSchema(), null);
        wf.addWorkflowComp("capture", capture, Map.of(), null);
        wf.addWorkflowComp("msg", FlowMessageNode.fromConfigs("msg", Map.of("template", "已受理")),
                Map.of(), null);
        wf.addConnection("start", "capture");
        wf.addConnection("capture", "msg");
        if ("success".equals(mode)) {
            wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{result}}")),
                    Map.of("userFields", Map.of("result", "done")), null);
            wf.addConnection("msg", "end");
        } else if ("empty-answer".equals(mode)) {
            wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{result}}")),
                    Map.of("userFields", Map.of("result", "")), null);
            wf.addConnection("msg", "end");
        } else if ("interrupt".equals(mode)) {
            wf.addWorkflowComp("ask", FlowQuestionerNode.fromConfigs("ask", Map.of(
                    "questionContent", "请问您计划哪天入住，住几晚？",
                    "extractFieldsFromResponse", false)), Map.of(), null);
            wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{result}}")),
                    Map.of("userFields", Map.of("result", "${ask.userFields.USER_RESPONSE}")), null);
            wf.addConnection("msg", "ask");
            wf.addConnection("ask", "end");
        } else {
            wf.addWorkflowComp("boom", new FailingComponent(), Map.of(), null);
            wf.setEndComp("end", FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{result}}")),
                    Map.of("userFields", Map.of("result", "${start.query}")), null);
            wf.addConnection("msg", "boom");
            wf.addConnection("boom", "end");
        }
        return wf;
    }

    private static List<Object> drain(Iterator<Object> frames) {
        List<Object> out = new ArrayList<>();
        while (frames.hasNext()) {
            out.add(frames.next());
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapFrame(Object item) {
        return (Map<String, Object>) item;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> frameData(Object item) {
        return (Map<String, Object>) mapFrame(item).get("data");
    }

    private static WorkflowRun run(String conversationId, String mode, SessionCapture capture) {
        WorkflowGraphControllerWorkflowExecutor executor = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> workflow(mode, capture), new AgentSession(conversationId, null, null));
        return executor.createRun(context("wf-" + conversationId), conversationId);
    }

    @Test
    void nonEmptyAnswerRunReleasesMirror() {
        SessionCapture capture = new SessionCapture();
        WorkflowRun run = run("msg-success", "success", capture);

        List<Object> frames = drain(run.astream(Map.of("query", "hi")));

        assertThat(frameData(frames.get(0)).get("answer")).isEqualTo("done");
        assertThat(FlowMessageEngine.drainSessionMessageOutputs(capture.sessionId()))
                .as("mirror must not outlive a completed run with a non-empty answer").isEmpty();
    }

    @Test
    void emptyAnswerStillUsesMirrorFallbackThenReleasesIt() {
        SessionCapture capture = new SessionCapture();
        WorkflowRun run = run("msg-empty-answer", "empty-answer", capture);

        List<Object> frames = drain(run.astream(Map.of("query", "hi")));

        assertThat(frameData(frames.get(0)).get("answer"))
                .as("empty end answer falls back to the last jiuwen.message record")
                .isEqualTo("已受理");
        assertThat(FlowMessageEngine.drainSessionMessageOutputs(capture.sessionId())).isEmpty();
    }

    @Test
    void interruptedRunReleasesMirror() {
        SessionCapture capture = new SessionCapture();
        WorkflowRun run = run("msg-interrupt", "interrupt", capture);

        List<Object> frames = drain(run.astream(Map.of("query", "帮我订酒店")));

        assertThat(mapFrame(frames.get(frames.size() - 1)).get("type")).isEqualTo("controller_interrupt");
        assertThat(run.getExecuteStatus()).isEqualTo("interrupted");
        assertThat(FlowMessageEngine.drainSessionMessageOutputs(capture.sessionId()))
                .as("mirror must not outlive an interrupted run").isEmpty();
    }

    @Test
    void failedRunReleasesMirror() {
        SessionCapture capture = new SessionCapture();
        WorkflowRun run = run("msg-failure", "failure", capture);

        assertThatThrownBy(() -> run.astream(Map.of("query", "hi")))
                .isInstanceOf(RuntimeException.class);
        assertThat(run.getExecuteStatus()).isEqualTo("error");
        assertThat(FlowMessageEngine.drainSessionMessageOutputs(capture.sessionId()))
                .as("mirror must not outlive a failed run").isEmpty();
    }
}

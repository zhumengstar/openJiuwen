/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.adapter.control.StudioSubWorkflowAssembler;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.flowexception.WorkflowAbortException;
import com.openjiuwen.studio.dsl.flowmessage.FlowMessageEngine;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowExceptionNode;
import com.openjiuwen.studio.dsl.nodes.FlowMessageNode;
import com.openjiuwen.studio.dsl.nodes.FlowQaNode;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;
import com.openjiuwen.studio.dsl.nodes.FlowSubWorkflowNode;
import com.openjiuwen.studio.dsl.testsupport.AssemblyTestSupport;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * NestedWorkflowTest for Studio DSL node-type extension (FEAT-031).
 *
 * @since 2026-08-17
 */

class NestedWorkflowTest {
    @Test
    void nested_invokesChildAndReturnsUserFields() {
        NodeBuildContext parentCtx = NodeBuildContext.defaults("wf");
        ComponentExecutable exec =
                AssemblyTestSupport.subWorkflowNode(
                        "nest",
                        Map.of("workflowId", "child"),
                        List.of(
                                new StudioSubWorkflowAssembler.OrderedChild(
                                        "s", FlowStartNode.fromConfigs("s", Map.of())),
                                new StudioSubWorkflowAssembler.OrderedChild(
                                        "e", FlowEndNode.fromConfigs("e", Map.of("responseTemplate", "{{answer}}")))),
                        parentCtx);
        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>)
                        exec.invoke(
                                Map.of("userFields", Map.of("q", "hello")),
                                mock(NodeSessionApi.class),
                                mock(ModelContext.class));
        assertThat(out).containsKey("userFields");
    }

    @Test
    void nested_abortFromChild_propagatesBareOnInvokeAndStream() {
        NodeBuildContext parentCtx = NodeBuildContext.defaults("wf");
        ComponentExecutable nest =
                AssemblyTestSupport.subWorkflowNode(
                        "nest",
                        Map.of("workflowId", "child"),
                        List.of(
                                new StudioSubWorkflowAssembler.OrderedChild(
                                        "s", FlowStartNode.fromConfigs("s", Map.of())),
                                new StudioSubWorkflowAssembler.OrderedChild(
                                        "ex",
                                        FlowExceptionNode.fromConfigs(
                                                "ex",
                                                Map.of(
                                                        "errorCode",
                                                        "E_ABORT",
                                                        "errorMessage",
                                                        "stop")))),
                        parentCtx);
        Map<String, Object> inputs = Map.of("userFields", Map.of());
        assertThatThrownBy(() -> nest.invoke(inputs, mock(NodeSessionApi.class), mock(ModelContext.class)))
                .isInstanceOf(WorkflowAbortException.class);
        assertThatThrownBy(
                        () ->
                                nest.stream(inputs, mock(NodeSessionApi.class), mock(ModelContext.class))
                                        .hasNext())
                .isInstanceOf(WorkflowAbortException.class);
    }

    /**
     * M33 (issue #406) end-to-end: a real nested run — {@code parent-wf → node_sub(subWorkflow) →
     * child-wf} whose child graph holds a Message node — must record the child graph as host, the
     * parent graph as root, depth 1 and the nesting node's executable id as the parent prefix.
     * This is the production path a consumer uses to tell root vs nested messages apart, so it is
     * pinned against regression rather than reconstructed by hand.
     */
    // core 0.1.17 分叉二（agent-core-java issue #203）已由 RuntimeSessionBridge 适配：
    // 子工作流会话经桥活共享 caller bucket，message_outputs 写 commit 回 caller。
    @Test
    void nestedCoreRunMessageScopeRecordsRootDepthAndParentPrefix() {
        NodeBuildContext parentCtx = NodeBuildContext.defaults("parent-wf");
        FlowSubWorkflowNode nest =
                AssemblyTestSupport.subWorkflowNode(
                        "node_sub",
                        Map.of("workflowId", "child-wf", "useCoreSubWorkflow", true),
                        List.of(
                                new StudioSubWorkflowAssembler.OrderedChild(
                                        "s", FlowStartNode.fromConfigs("s", Map.of())),
                                new StudioSubWorkflowAssembler.OrderedChild(
                                        "msg", FlowMessageNode.fromConfigs("msg", Map.of("template", "hi"))),
                                new StudioSubWorkflowAssembler.OrderedChild(
                                        "e", FlowEndNode.fromConfigs("e", Map.of("responseTemplate", "{{answer}}")))),
                        parentCtx);

        WorkflowSession parent = new WorkflowSession("parent-wf", null, null, InMemoryState.create(), null);
        NodeSessionApi session = new NodeSessionApi(new NodeSession(parent, "node_sub"));
        nest.invoke(Map.of("userFields", Map.of()), session, null);

        assertThat(lastMessageOutput(session))
                .containsEntry("host_workflow_id", "child-wf")
                .containsEntry("root_workflow_id", "parent-wf")
                .containsEntry("workflow_nesting_depth", 1)
                .containsEntry("parent_executable_prefix", "node_sub")
                .containsEntry("message_component_id", "msg")
                .containsEntry("executable_id", "node_sub.msg");
    }

    /**
     * Stream-path twin of {@link #nestedCoreRunMessageScopeRecordsRootDepthAndParentPrefix}:
     * core 0.1.17 {@code streamSubWorkflow} funnels into the same {@code createSubWorkflowSession}
     * (issue #203 fork two), so the stream path must bridge through
     * {@code RuntimeSessionBridge} just like the invoke path — otherwise the child graph writes
     * {@code message_outputs} only into the freshly created empty state and the caller's
     * {@code global_state} bucket stays empty.
     */
    // core 0.1.17 分叉二（agent-core-java issue #203）stream 路同须桥接：
    // 子图执行期 message_outputs 写经共享 bucket commit 回 caller。
    @Test
    void nestedCoreStreamMessageScopeRecordsRootDepthAndParentPrefix() {
        NodeBuildContext parentCtx = NodeBuildContext.defaults("parent-wf");
        FlowSubWorkflowNode nest =
                AssemblyTestSupport.subWorkflowNode(
                        "node_sub",
                        Map.of("workflowId", "child-wf", "useCoreSubWorkflow", true),
                        List.of(
                                new StudioSubWorkflowAssembler.OrderedChild(
                                        "s", FlowStartNode.fromConfigs("s", Map.of())),
                                new StudioSubWorkflowAssembler.OrderedChild(
                                        "msg", FlowMessageNode.fromConfigs("msg", Map.of("template", "hi"))),
                                new StudioSubWorkflowAssembler.OrderedChild(
                                        "e", FlowEndNode.fromConfigs("e", Map.of("responseTemplate", "{{answer}}")))),
                        parentCtx);

        WorkflowSession parent = new WorkflowSession("parent-wf", null, null, InMemoryState.create(), null);
        NodeSessionApi session = new NodeSessionApi(new NodeSession(parent, "node_sub"));
        Iterator<Object> frames = nest.stream(Map.of("userFields", Map.of()), session, null);
        while (frames.hasNext()) {
            frames.next();
        }

        assertThat(session.dumpState().get("global_state"))
                .asInstanceOf(InstanceOfAssertFactories.MAP)
                .containsKey(FlowMessageEngine.MESSAGE_OUTPUTS_KEY)
                .as("stream path must share the caller global_state bucket");
        assertThat(lastMessageOutput(session))
                .containsEntry("host_workflow_id", "child-wf")
                .containsEntry("root_workflow_id", "parent-wf")
                .containsEntry("workflow_nesting_depth", 1)
                .containsEntry("parent_executable_prefix", "node_sub")
                .containsEntry("message_component_id", "msg")
                .containsEntry("executable_id", "node_sub.msg");
    }

    /**
     * M30 (issue #406) reachability pin — a child QA node's stream frames do <em>not</em> reach the
     * parent sub-workflow engine: only child <em>End</em> node frames are routed into the
     * sub-workflow stream (Java {@code Vertex.sendToSubWorkflowStream} / Python
     * {@code vertex._process_chunk}: {@code is_end_node and is_sub_graph}), which is why
     * {@code FlowSubWorkflowEngine.handlePartialContentFrame} / {@code handleMessageNodeEndFrame}
     * never see the QA frame — {@code needReply=false} or not. The QA frame reaches the
     * controller-level consumer instead, and the parent completes normally.
     *
     * <p>The engine-side contract for such a frame is pinned separately by
     * {@code FlowSubWorkflowEngineTest.qaFrameWithoutNeedReplyMarksChildInterrupted}.
     */
    @Test
    void nestedCoreRunQaChildWithoutNeedReplyCompletes() {
        NodeBuildContext parentCtx = NodeBuildContext.defaults("parent-wf");
        FlowSubWorkflowNode nest =
                AssemblyTestSupport.subWorkflowNode(
                        "node_sub",
                        Map.of("workflowId", "child-wf", "useCoreSubWorkflow", true),
                        List.of(
                                new StudioSubWorkflowAssembler.OrderedChild(
                                        "qa",
                                        FlowQaNode.fromConfigs(
                                                "qa",
                                                Map.of(
                                                        "needReply",
                                                        false,
                                                        "qaStrategy",
                                                        "index",
                                                        "options",
                                                        List.of("请问城市?")))),
                                new StudioSubWorkflowAssembler.OrderedChild(
                                        "e", FlowEndNode.fromConfigs("e", Map.of("responseTemplate", "{{answer}}")))),
                        parentCtx);

        WorkflowSession parent = new WorkflowSession("parent-wf", null, null, InMemoryState.create(), null);
        NodeSessionApi session = new NodeSessionApi(new NodeSession(parent, "node_sub"));

        List<Map<String, Object>> frames = new ArrayList<>();
        Iterator<Object> it = nest.stream(Map.of("userFields", Map.of()), session, null);
        while (it.hasNext()) {
            frames.add(frameOf(it.next()));
        }

        assertThat(frames.stream().map(f -> f.get("type")).toList())
                .doesNotContain("user_interact")
                .contains("workflow_end");
        Map<String, Object> endData = frameOf(frames.get(frames.size() - 1).get("data"));
        assertThat(frameOf(endData.get("user_fields")))
                .containsEntry("nestedWorkflowState", "end")
                .containsEntry("response", "请问城市?");
    }

    /**
     * Copies any frame-shaped object into a string-keyed map.
     *
     * @param frame frame or data payload
     * @return string-keyed copy
     */
    private static Map<String, Object> frameOf(Object frame) {
        if (!(frame instanceof Map<?, ?> m)) {
            throw new AssertionError("not a map: " + frame);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    /**
     * Last {@code message_outputs} record reachable from a session's state dump.
     *
     * <p>The bucket lives in the shared {@code global_state} of the root session; the child node's
     * write is staged there and only {@code dump()} exposes it ({@code getGlobalState} resolves
     * through the node-scoped view and does not see a sibling node's write).
     *
     * @param session session whose state to inspect
     * @return last appended record
     */
    private static Map<String, Object> lastMessageOutput(NodeSessionApi session) {
        Map<String, Object> dump = session.dumpState();
        Object global = dump.get("global_state");
        if (!(global instanceof Map<?, ?> globalMap)
                || !(globalMap.get(FlowMessageEngine.MESSAGE_OUTPUTS_KEY) instanceof List<?> bucket)
                || bucket.isEmpty()) {
            throw new AssertionError("no message_outputs in global_state: " + dump);
        }
        Object last = bucket.get(bucket.size() - 1);
        if (!(last instanceof Map<?, ?> record)) {
            throw new AssertionError("message_outputs record is not a map: " + last);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        record.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }
}

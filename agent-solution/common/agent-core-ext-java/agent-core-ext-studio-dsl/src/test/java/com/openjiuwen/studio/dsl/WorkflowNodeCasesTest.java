/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.adapter.StudioStreamFrames;
import com.openjiuwen.studio.dsl.adapter.interact.FlowInputUtils;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.flowaggregate.FlowAggregateConfig;
import com.openjiuwen.studio.dsl.flowend.FlowEndEngine;
import com.openjiuwen.studio.dsl.flowmessage.FlowMessageEngine;
import com.openjiuwen.studio.dsl.nodes.FlowAggregateNode;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowExceptionNode;
import com.openjiuwen.studio.dsl.nodes.FlowInputNode;
import com.openjiuwen.studio.dsl.nodes.FlowMessageNode;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Java ports of {@code jiuwen/test/cases/workflow_node} first-batch pure-node cases:
 * aggregate / message / input utils / end / exception.
 *
 * <p>Python sources: {@code test_flow_aggregate_cases.py}, {@code test_flow_message_cases.py},
 * {@code test_flow_input.py} (unit), ExceptionInfo abort path.
 *
 * @since 2026-08-25
 */

class WorkflowNodeCasesTest {
@SuppressWarnings("unchecked")
    private static Map<String, Object> uf(Object invokeOut) {
        Map<String, Object> out = (Map<String, Object>) invokeOut;
        return (Map<String, Object>) out.get("userFields");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> invokeMap(Object invokeOut) {
        return (Map<String, Object>) invokeOut;
    }

    // --- test_flow_aggregate_cases.py ---

    @Nested
    class AggregateCases {
        @Test
        void firstNonNullStringsPicksFirstNonEmpty() {
            ComponentExecutable exec = FlowAggregateNode.fromConfigs("agg1", Map.of("mode", "first-non-null", "groups",
                    Map.of("merged", List.of("x", "y"))));
            NodeSessionApi session = null;
            assertThat(
                            uf(
                                    exec.invoke(
                                            Map.of("userFields", Map.of("x", "", "y", "second")),
                                            session,
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext())))
                    .containsEntry("merged", "second");
        }

        @Test
        void firstNonNullNonStringPicksFirstNotNone() {
            ComponentExecutable exec = FlowAggregateNode.fromConfigs("agg1", Map.of("groups", Map.of("n", List.of("a",
                    "b"))));
            Map<String, Object> allNull = new HashMap<>();
            allNull.put("a", null);
            allNull.put("b", null);
            NodeSessionApi session = null;
            assertThat(
                            uf(
                                            exec.invoke(
                                                    Map.of("userFields", allNull),
                                                    session,
                                                    new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                                    .get("n"))
                    .isNull();
            assertThat(
                            uf(
                                    exec.invoke(
                                            Map.of("userFields", Map.of("a", 2, "b", 7)),
                                            session,
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext())))
                    .containsEntry("n", 2);
        }

        @Test
        void groupsAsListOfDicts() {
            ComponentExecutable exec = FlowAggregateNode.fromConfigs("agg1", Map.of(
                                    "groups",
                                    List.of(Map.of("id", "o1", "value_list", List.of("p", "q")))));
            NodeSessionApi session = null;
            assertThat(
                            uf(
                                    exec.invoke(
                                            Map.of("userFields", Map.of("p", "", "q", "v")),
                                            session,
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext())))
                    .containsEntry("o1", "v");
        }

        @Test
        void dictValuesSameShapeOk() {
            ComponentExecutable exec = FlowAggregateNode.fromConfigs("agg1", Map.of("groups", Map.of("d", List.of("a",
                    "b"))));
            NodeSessionApi session = null;
            assertThat(
                            uf(
                                    exec.invoke(
                                            Map.of("userFields", Map.of("a", Map.of("k", 0), "b", Map.of("k", 1))),
                                            session,
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext())))
                    .containsEntry("d", Map.of("k", 0));
        }

        @Test
        void dictValuesTypeMismatchRaises() {
            ComponentExecutable exec = FlowAggregateNode.fromConfigs("agg1", Map.of("groups", Map.of("d", List.of("a",
                    "b"))));
            NodeSessionApi session = null;
            assertThatThrownBy(
                            () ->
                                    exec.invoke(
                                            Map.of(
                                                    "userFields",
                                                    Map.of("a", Map.of("k", 1), "b", Map.of("k", "s"))),
                                            session,
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(NodeExecutionException.class);
        }

        @Test
        void scalarTypeMismatchRaises() {
            ComponentExecutable exec = FlowAggregateNode.fromConfigs("agg1", Map.of("groups", Map.of("m", List.of("a",
                    "b"))));
            NodeSessionApi session = null;
            assertThatThrownBy(
                            () ->
                                    exec.invoke(
                                            Map.of("userFields", Map.of("a", 1, "b", "x")),
                                            session,
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(NodeExecutionException.class);
        }

        @Test
        void unsupportedModeRaises() {
            ComponentExecutable exec = FlowAggregateNode.fromConfigs("agg1", Map.of("mode", "merge-all", "groups",
                    Map.of("x", List.of("a"))));
            NodeSessionApi session = null;
            assertThatThrownBy(
                            () ->
                                    exec.invoke(
                                            Map.of("userFields", Map.of("a", 1)),
                                            session,
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(NodeExecutionException.class)
                    .hasMessageContaining("unsupported aggregate mode");
        }

        @Test
        void flatInputsWhenNoUserFieldsKey() {
            ComponentExecutable exec = FlowAggregateNode.fromConfigs("agg1", Map.of("groups", Map.of("o", List.of("a",
                    "b"))));
            NodeSessionApi session = null;
            assertThat(
                            uf(
                                    exec.invoke(
                                            Map.of("a", "", "b", "z"),
                                            session,
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext())))
                    .containsEntry("o", "z");
        }

        @Test
        void invalidConfRaises() {
            assertThatThrownBy(() -> FlowAggregateConfig.fromNodeConfigs(Map.of()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("conf is required");
        }

        @Test
        void emptyGroupsReturnsEmptyUserFields() {
            ComponentExecutable exec = FlowAggregateNode.fromConfigs("agg1", Map.of("groups", Map.of()));
            NodeSessionApi session = null;
            assertThat(
                            uf(
                                    exec.invoke(
                                            Map.of("userFields", Map.of("a", 1)),
                                            session,
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext())))
                    .isEmpty();
        }

        @Test
        void emptyUserFieldsFallsBackToFlatInputs() {
            ComponentExecutable exec = FlowAggregateNode.fromConfigs("agg1", Map.of("groups", Map.of("o", List.of("a",
                    "b"))));
            NodeSessionApi session = null;
            assertThat(
                            uf(
                                    exec.invoke(
                                            Map.of("userFields", Map.of(), "a", "", "b", "z"),
                                            session,
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext())))
                    .containsEntry("o", "z");
        }

        @Test
        void collectJoinsIteratorChunksThenAggregates() {
            ComponentExecutable exec = FlowAggregateNode.fromConfigs("agg1", Map.of("groups", Map.of("merged",
                    List.of("stream", "fallback"))));
            Map<String, Object> in =
                    Map.of(
                            "userFields",
                            Map.of(
                                    "stream",
                                    List.of("hel", "lo").iterator(),
                                    "fallback",
                                    "x"));
            NodeSessionApi session = null;
            @SuppressWarnings("unchecked")
            Map<String, Object> out =
                    (Map<String, Object>) exec.collect(
                            in,
                            session,
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            @SuppressWarnings("unchecked")
            Map<String, Object> fields = (Map<String, Object>) out.get("userFields");
            assertThat(fields).containsEntry("merged", "hello");
        }
    }

    // --- test_flow_message_cases.py (node-level) ---

    @Nested
    class MessageCases {
        @Test
        void invokeFromUserFields() {
            NodeSessionApi session = mock(NodeSessionApi.class);
            when(session.getWorkflowId()).thenReturn("message_unit_wf");
            when(session.getExecutableId()).thenReturn("msg1");
            AtomicReference<Object> global = new AtomicReference<>();
            when(session.getGlobalState("message_outputs")).thenAnswer(inv -> global.get());
            doAnswer(inv -> {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> patch = inv.getArgument(0);
                        global.set(patch.get("message_outputs"));
                        return null;
                    })
                    .when(session)
                    .updateGlobalState(any());

            ComponentExecutable exec = FlowMessageNode.fromConfigs("msg1", Map.of("template", "您好，{{name}}！"));
            Map<String, Object> fields =
                    invokeMap(exec.invoke(Map.of("userFields", Map.of("name", "李四")), session, null));
            assertThat(fields.get("result")).isEqualTo("您好，李四！");
            assertThat(fields).doesNotContainKey("should_interrupt").doesNotContainKey("message_outputs");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> stored = (List<Map<String, Object>>) global.get();
            assertThat(stored).hasSize(1);
            assertThat(stored.get(0)).containsEntry("node_type", "message").containsEntry("output", "您好，李四！");
            assertThat(stored.get(0)).containsEntry("host_workflow_id", "message_unit_wf");
            assertThat(stored.get(0)).containsEntry("message_component_id", "msg1");
            assertThat(stored.get(0).get("time_stamp").toString()).contains("+08:00");
        }

        @Test
        void invokeFlatDictWhenNoUserFields() {
            ComponentExecutable exec = FlowMessageNode.fromConfigs("msg1", Map.of("template", "计数={{count}}"));
            assertThat(invokeMap(exec.invoke(Map.of("count", "1"), mock(NodeSessionApi.class), null)).get("result"))
                    .isEqualTo("计数=1");
        }

        @Test
        void streamFramesAndEndFrame() {
            NodeSessionApi session = mock(NodeSessionApi.class);
            List<Map<String, Object>> written = new ArrayList<>();
            doAnswer(inv -> {
                        written.add(inv.getArgument(0));
                        return null;
                    })
                    .when(session)
                    .writeCustomStream(any());

            ComponentExecutable exec = FlowMessageNode.fromConfigs("msg1", Map.of("template", "前缀{{mid}}后缀"));
            List<Map<String, Object>> chunks = new ArrayList<>();
            Iterator<Object> it = exec.stream(Map.of("userFields", Map.of("mid", "内容")), session, null);
            while (it.hasNext()) {
                @SuppressWarnings("unchecked")
                Map<String, Object> frame = (Map<String, Object>) it.next();
                chunks.add(frame);
            }
            // M6: one frame per template segment (static / variable / static), then message_end
            assertThat(chunks).hasSize(4);
            assertThat(chunks.stream().map(c -> c.get("type")).toList())
                    .containsExactly(
                            FlowMessageEngine.MESSAGE_NODE_STREAM,
                            FlowMessageEngine.MESSAGE_NODE_STREAM,
                            FlowMessageEngine.MESSAGE_NODE_STREAM,
                            StudioStreamFrames.MESSAGE_NODE_END);
            assertThat(chunks.stream()
                            .map(c -> (Object) ((Map<?, ?>) c.get("payload")).get("result"))
                            .toList())
                    .containsExactly("前缀", "内容", "后缀", "前缀内容后缀");
            assertThat(chunks.stream().map(c -> c.get("index")).toList()).containsExactly(0, 1, 2, 3);
            assertThat(chunks.get(0).get("payload")).isEqualTo(Map.of("result", "前缀"));
            assertThat(chunks.get(3).get("type")).isEqualTo(StudioStreamFrames.MESSAGE_NODE_END);
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = (Map<String, Object>) chunks.get(3).get("payload");
            assertThat(payload.get("result")).isEqualTo("前缀内容后缀");
            assertThat(payload.get("enable_history")).isEqualTo(true);
            assertThat(written.stream().map(m -> m.get("type")).toList())
                    .contains(StudioStreamFrames.PARTIAL_CONTENT, StudioStreamFrames.MESSAGE_NODE_END);
        }

        @Test
        void streamEnableHistoryFalseString() {
            ComponentExecutable exec = FlowMessageNode.fromConfigs("msg1", Map.of("template", "固定句", "enable_history",
                    "false"));
            Iterator<Object> it = exec.stream(Map.of("userFields", Map.of()), mock(NodeSessionApi.class), null);
            Map<String, Object> last = null;
            while (it.hasNext()) {
                @SuppressWarnings("unchecked")
                Map<String, Object> frame = (Map<String, Object>) it.next();
                last = frame;
            }
            assertThat(last).isNotNull();
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = (Map<String, Object>) last.get("payload");
            assertThat(payload.get("enable_history")).isEqualTo(false);
        }

        @Test
        void streamStructTemplateOnEndFrame() {
            ComponentExecutable exec = FlowMessageNode.fromConfigs("msg1", Map.of(
                                    "template",
                                    "正文块",
                                    "isStructMessage",
                                    true,
                                    "struct_output_template",
                                    "包装开始：{{_NODE_OUTPUT}}：包装结束"));
            Iterator<Object> it = exec.stream(Map.of("userFields", Map.of()), mock(NodeSessionApi.class), null);
            Map<String, Object> last = null;
            while (it.hasNext()) {
                @SuppressWarnings("unchecked")
                Map<String, Object> frame = (Map<String, Object>) it.next();
                last = frame;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = (Map<String, Object>) last.get("payload");
            assertThat(payload.get("answer")).isEqualTo("包装开始：正文块：包装结束");
            assertThat(payload.get("origin_answer")).isEqualTo("正文块");
            assertThat(payload.get("is_struct_message")).isEqualTo(true);
        }

        @Test
        void eventTaskCompletionSetsEndInterrupt() {
            NodeSessionApi session = mock(NodeSessionApi.class);
            List<Map<String, Object>> written = new ArrayList<>();
            doAnswer(inv -> {
                        written.add(inv.getArgument(0));
                        return null;
                    })
                    .when(session)
                    .writeCustomStream(any());

            invokeMap(
                    FlowMessageNode.fromConfigs("m", Map.of(
                                    "template",
                                    "占位",
                                    "event",
                                    Map.of("type", "task_completion")))
                            .invoke(Map.of("userFields", Map.of()), session, null));
            @SuppressWarnings("unchecked")
            Map<String, Object> endData =
                    (Map<String, Object>)
                            written.stream()
                                    .filter(m -> StudioStreamFrames.MESSAGE_NODE_END.equals(m.get("type")))
                                    .findFirst()
                                    .orElseThrow()
                                    .get("data");
            assertThat(endData.get("should_interrupt")).isEqualTo(true);
        }

        @Test
        void streamDoesNotAppendMessageOutputs() {
            NodeSessionApi session = mock(NodeSessionApi.class);
            AtomicReference<Object> global = new AtomicReference<>();
            when(session.getGlobalState("message_outputs")).thenAnswer(inv -> global.get());
            doAnswer(inv -> {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> patch = inv.getArgument(0);
                        global.set(patch.get("message_outputs"));
                        return null;
                    })
                    .when(session)
                    .updateGlobalState(any());

            ComponentExecutable exec = FlowMessageNode.fromConfigs("msg1", Map.of("template", "x"));
            Iterator<Object> it = exec.stream(Map.of("userFields", Map.of()), session, null);
            while (it.hasNext()) {
                it.next();
            }
            assertThat(global.get()).isNull();
        }

        @Test
        void collectDelegatesToInvoke() {
            NodeSessionApi session = mock(NodeSessionApi.class);
            AtomicReference<Object> global = new AtomicReference<>();
            when(session.getGlobalState("message_outputs")).thenAnswer(inv -> global.get());
            doAnswer(inv -> {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> patch = inv.getArgument(0);
                        global.set(patch.get("message_outputs"));
                        return null;
                    })
                    .when(session)
                    .updateGlobalState(any());

            ComponentExecutable exec = FlowMessageNode.fromConfigs("msg1", Map.of("template", "c={{v}}"));
            @SuppressWarnings("unchecked")
            Map<String, Object> out =
                    (Map<String, Object>) exec.collect(Map.of("userFields", Map.of("v", "1")), session, null);
            assertThat(out.get("result")).isEqualTo("c=1");
            assertThat(global.get()).isNotNull();
        }

        @Test
        void missingTemplateRaises() {
            assertThatThrownBy(
                            () ->
                                    FlowMessageNode.fromConfigs("m", Map.of()))
                    .isInstanceOf(NodeExecutionException.class)
                    .hasMessageContaining("template");
        }

        @Test
        void emptyTemplateRaises() {
            assertThatThrownBy(
                            () ->
                                    FlowMessageNode.fromConfigs("m", Map.of("template", "")))
                    .isInstanceOf(NodeExecutionException.class);
        }

        @Test
        void fromFieldsMatchesDictConfigInvoke() {
            ComponentExecutable a = FlowMessageNode.fromConfigs("m", Map.of("template", "答：{{q}}", "output_mode",
                    "text"));
            ComponentExecutable b = FlowMessageNode.fromConfigs("m", Map.of("template", "答：{{q}}", "outputMode",
                    "text"));
            Map<String, Object> in = Map.of("userFields", Map.of("q", "杭州天气？"));
            assertThat(invokeMap(a.invoke(in, mock(NodeSessionApi.class), null)).get("result"))
                    .isEqualTo(invokeMap(b.invoke(in, mock(NodeSessionApi.class), null)).get("result"))
                    .isEqualTo("答：杭州天气？");
        }

        // --- M33 (issue #406): scope fields must describe the real nesting layer ---
        //
        // The single-level production path (real sub-workflow run → Message → scope fields) is pinned
        // end-to-end by NestedWorkflowTest.nestedCoreRunMessageScopeRecordsRootDepthAndParentPrefix.
        // The hand-built session chains below stay for what that run cannot reach: depth 2 and the
        // root-graph control (no parent prefix key).

        /**
         * Root graph: depth 0, {@code root_workflow_id == host_workflow_id} and no parent prefix
         * (Python only writes the key when {@code parent_id()} is truthy).
         */
        @Test
        void rootWorkflowScopeKeepsHostAsRootAndOmitsParentPrefix() {
            WorkflowSession root = new WorkflowSession("root-wf", null, null, InMemoryState.create(), null);
            NodeSessionApi session = new NodeSessionApi(new NodeSession(root, "msg1", "message"));

            Map<String, Object> rec = messageScope("msg1", session);

            assertThat(rec)
                    .containsEntry("host_workflow_id", "root-wf")
                    .containsEntry("root_workflow_id", "root-wf")
                    .containsEntry("workflow_nesting_depth", 0)
                    .containsEntry("executable_id", "msg1")
                    .doesNotContainKey("parent_executable_prefix");
        }

        /**
         * Second nesting level keeps the original root id and accumulates the executable prefix.
         */
        @Test
        void secondNestingLevelKeepsRootIdAndReportsDepthTwo() {
            WorkflowSession root = new WorkflowSession("root-wf", null, null, InMemoryState.create(), null);
            NodeSession nest1 = new NodeSession(root, "nest1", "jiuwen.subWorkflow");
            // core 0.1.17 官方嵌套链：子工作流会话为 WorkflowRuntimeSession（subGraph，
            // executableId 续链），节点会话经 nodeSession 工厂 —— SubWorkflowSession 已移除
            com.openjiuwen.core.workflow.internal.WorkflowRuntimeSession layer1 =
                    new com.openjiuwen.core.workflow.internal.WorkflowRuntimeSession(
                            "child-wf", nest1, null, null, null,
                            nest1.parentId(), nest1.executableId(), "nest1", "jiuwen.subWorkflow", 1);
            layer1.setMainWorkflowId("root-wf");
            com.openjiuwen.core.workflow.internal.WorkflowRuntimeSession nest2 =
                    com.openjiuwen.core.workflow.internal.WorkflowRuntimeSession.nodeSession(layer1, "nest2");
            com.openjiuwen.core.workflow.internal.WorkflowRuntimeSession layer2 =
                    new com.openjiuwen.core.workflow.internal.WorkflowRuntimeSession(
                            "grandchild-wf", nest2, null, null, null,
                            layer1.executableId(), nest2.executableId(), "nest2", "jiuwen.subWorkflow", 2);
            layer2.setMainWorkflowId("root-wf");
            NodeSessionApi session = new NodeSessionApi(
                    com.openjiuwen.core.workflow.internal.WorkflowRuntimeSession.nodeSession(layer2, "msg1"));

            Map<String, Object> rec = messageScope("msg1", session);

            assertThat(rec)
                    .containsEntry("host_workflow_id", "grandchild-wf")
                    .containsEntry("root_workflow_id", "root-wf")
                    .containsEntry("workflow_nesting_depth", 2)
                    .containsEntry("parent_executable_prefix", "nest1.nest2")
                    .containsEntry("executable_id", "nest1.nest2.msg1");
        }

        /**
         * Message record for one session (invoke path — appends to {@code message_outputs}).
         *
         * <p>The session is spied only to capture the appended bucket; every scope lookup still runs
         * against the real {@code NodeSession} chain.
         *
         * @param nodeId message node id
         * @param realSession real session carrying the nesting chain
         * @return stored record
         */
        @SuppressWarnings("unchecked")
        private static Map<String, Object> messageScope(String nodeId, NodeSessionApi realSession) {
            NodeSessionApi session = spy(realSession);
            AtomicReference<Map<String, Object>> written = new AtomicReference<>();
            doAnswer(inv -> {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> patch = inv.getArgument(0);
                        written.set(patch);
                        return null;
                    })
                    .when(session)
                    .updateGlobalState(any());

            FlowMessageNode node = FlowMessageNode.fromConfigs(nodeId, Map.of("template", "hi"));
            node.invoke(Map.of("userFields", Map.of()), session, null);

            Map<String, Object> patch = written.get();
            if (patch == null || !(patch.get(FlowMessageEngine.MESSAGE_OUTPUTS_KEY) instanceof List<?> list)
                    || list.isEmpty()) {
                throw new AssertionError("expected one message_outputs record, got: " + patch);
            }
            return (Map<String, Object>) list.get(list.size() - 1);
        }
    }

    // --- test_flow_input.py unit helpers ---

    @Nested
    class InputUtilsCases {
        @Test
        void needInputsMessage() {
            Map<String, Object> config =
                    Map.of(
                            "userFields",
                            Map.of(
                                    "inputs",
                                    List.of(Map.of(
                                            "id", "name", "type", "string", "required", true, "description", "用户姓名"))));
            String message = FlowInputUtils.buildInputsMessage(config);
            assertThat(message).contains("\"name\"").contains("\"type\":\"string\"");
            assertThat(message).doesNotContain("\"id\"");
        }

        @Test
        void parseUserResponse() {
            assertThat(FlowInputUtils.parseUserResponse("name:张三\nage:25"))
                    .containsEntry("name", "张三")
                    .containsEntry("age", "25");
            assertThat(FlowInputUtils.parseUserResponse("{\"name\": \"李四\", \"age\": \"30\"}"))
                    .containsEntry("name", "李四")
                    .containsEntry("age", "30");
            assertThat(FlowInputUtils.parseUserResponse("")).isEmpty();
            assertThat(FlowInputUtils.parseUserResponse(null)).isEmpty();
        }

        @Test
        void validateInputs() {
            Map<String, Object> config =
                    Map.of(
                            "userFields",
                            Map.of(
                                    "inputs",
                                    List.of(
                                            Map.of("id", "name", "type", "string", "required", true),
                                            Map.of("id", "age", "type", "number", "required", false),
                                            Map.of("id", "active", "type", "boolean", "required", false))));
            Map<String, Object> inputs = new HashMap<>(Map.of("name", "张三", "age", "25", "active", "true"));
            FlowInputUtils.validateInputs(inputs, config);
            assertThat(inputs.get("age")).isInstanceOf(Number.class);
            assertThat(inputs.get("active")).isEqualTo(true);
            assertThatThrownBy(() -> FlowInputUtils.validateInputs(new HashMap<>(Map.of("age", "25")), config))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("name");
        }

        @Test
        void inputFirstPassAndResume() {
            AtomicReference<Map<String, Object>> stateBucket = new AtomicReference<>(new HashMap<>());
            NodeSessionApi session = mock(NodeSessionApi.class);
            when(session.getState(any())).thenAnswer(inv -> {
                Object key = inv.getArgument(0);
                if (key == null) {
                    return stateBucket.get();
                }
                return stateBucket.get().get(String.valueOf(key));
            });
            doAnswer(inv -> {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> patch = inv.getArgument(0);
                        Map<String, Object> cur = new HashMap<>(stateBucket.get());
                        cur.putAll(patch);
                        stateBucket.set(cur);
                        return null;
                    })
                    .when(session)
                    .updateState(any());

            ComponentExecutable exec = FlowInputNode.fromConfigs("i", Map.of(
                                    "userFields",
                                    Map.of(
                                            "inputs",
                                            List.of(Map.of("id", "name", "required", true, "type", "string")))));
            assertThat(exec.invoke(Map.of("userFields", Map.of()), session, null)).isEqualTo(Map.of());
            assertThat(uf(exec.invoke(Map.of("userFields", Map.of("name", "Bob")), session, null)))
                    .containsEntry("name", "Bob")
                    .doesNotContainKeys("inputReceived", "hangState");
        }
    }

    // --- end / exception node-level ---

    @Nested
    class EndAndExceptionCases {
        @Test
        void endMapsPrefixTemplateAndIdempotent() {
            NodeSessionApi session = mock(NodeSessionApi.class);
            AtomicReference<Object> done = new AtomicReference<>();
            when(session.getState(FlowEndEngine.scopedKey("e", FlowEndEngine.INVOKE_DONE_KEY)))
                    .thenAnswer(inv -> done.get());
            doAnswer(inv -> {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> patch = inv.getArgument(0);
                        done.set(patch.get(FlowEndEngine.scopedKey("e", FlowEndEngine.INVOKE_DONE_KEY)));
                        return null;
                    })
                    .when(session)
                    .updateState(any());

            ComponentExecutable exec = FlowEndNode.fromConfigs("e", Map.of("responseTemplate", "out={{val}}"));
            Map<String, Object> first =
                    uf(exec.invoke(Map.of("userFields", Map.of("val", "second", "#end_x", 1)), session, null));
            assertThat(first.get("response")).isEqualTo("out=second");
            assertThat(first.get("x")).isEqualTo(1);
            assertThat(first.get("__terminal__")).isEqualTo(true);

            @SuppressWarnings("unchecked")
            Map<String, Object> second =
                    (Map<String, Object>) exec.invoke(Map.of("userFields", Map.of("val", "again")), session, null);
            assertThat(second).isEmpty();
        }

        @Test
        void exceptionAbortEmitsAndThrows() {
            NodeSessionApi session = mock(NodeSessionApi.class);
            when(session.getGlobalState("__abort__")).thenReturn(null);
            List<Map<String, Object>> frames = new ArrayList<>();
            doAnswer(inv -> {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> f = inv.getArgument(0);
                        frames.add(f);
                        return null;
                    })
                    .when(session)
                    .writeCustomStream(any());

            ComponentExecutable exec =
                    FlowExceptionNode.fromConfigs("ex", Map.of());
            assertThatThrownBy(
                            () -> exec.invoke(Map.of("userFields",
                                    Map.of("error_code", 500, "message", "boom")), session, null))
                    .isInstanceOf(com.openjiuwen.studio.dsl.flowexception.WorkflowAbortException.class)
                    .satisfies(ex -> {
                        if (!(ex instanceof com.openjiuwen.studio.dsl.flowexception.WorkflowAbortException abort)) {
                            throw new AssertionError("expected WorkflowAbortException");
                        }
                        assertThat(abort.data()).containsEntry("message", "boom");
                    });
            assertThat(frames).isNotEmpty();
            assertThat(frames.get(0).get("type")).isEqualTo("workflow_exception");
            @SuppressWarnings("unchecked")
            Map<String, Object> data = (Map<String, Object>) frames.get(0).get("data");
            assertThat(data).containsEntry("jiuwen_exception_node_id", "ex").containsEntry("message", "boom");
        }

        @Test
        void exceptionSoftConfigIgnoredStillAborts() {
            ComponentExecutable exec = FlowExceptionNode.fromConfigs("ex",
                    Map.of("handleType", "soft", "defaultOutputs",
                    Map.of("fallback", true)));
            NodeSessionApi session = null;
            assertThatThrownBy(
                            () ->
                                    exec.invoke(
                                            Map.of("userFields", Map.of("message", "x")),
                                            session,
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(com.openjiuwen.studio.dsl.flowexception.WorkflowAbortException.class);
        }
    }
}

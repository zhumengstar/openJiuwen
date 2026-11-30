/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.adapter.StudioStreamFrames;
import com.openjiuwen.studio.dsl.adapter.control.StudioSubWorkflowAssembler;
import com.openjiuwen.studio.dsl.adapter.control.SubRequestScope;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowExceptionNode;
import com.openjiuwen.studio.dsl.nodes.FlowInputNode;
import com.openjiuwen.studio.dsl.nodes.FlowMessageNode;
import com.openjiuwen.studio.dsl.nodes.FlowQuestionerNode;
import com.openjiuwen.studio.dsl.nodes.FlowSetVariableNode;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;
import com.openjiuwen.studio.dsl.nodes.FlowSubWorkflowNode;
import com.openjiuwen.studio.dsl.support.InMemoryToolRegistry;
import com.openjiuwen.studio.dsl.testsupport.AssemblyTestSupport;
import com.openjiuwen.studio.dsl.util.SanitizeMessage;
import com.openjiuwen.studio.dsl.util.SessionStateIsolator;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Java port of high-value node-level cases from {@code test_sub_workflow.py}
 * ({@link FlowSubWorkflowNode}; mock session, no network).
 *
 * <p>Covers REQUEST enter/exit sync + nested stream (Python SubWorkflow.stream /
 * {@code _enter_sub_request_scope} / {@code _exit_sub_request_scope}).
 *
 * @since 2026-08-26
 */

class WorkflowNodeSubWorkflowCasesTest {
@SuppressWarnings("unchecked")
    private static Map<String, Object> uf(Object invokeOut) {
        Map<String, Object> out = (Map<String, Object>) invokeOut;
        return (Map<String, Object>) out.get("userFields");
    }

    private static StudioSubWorkflowAssembler.OrderedChild oc(String id, ComponentExecutable exec) {
        return new StudioSubWorkflowAssembler.OrderedChild(id, exec);
    }

    private static NodeBuildContext childBuildCtx() {
        return NodeBuildContext.defaults("wf_parent").childDepth();
    }

    private static ComponentExecutable nest(String wfId, StudioSubWorkflowAssembler.OrderedChild... children) {
        return AssemblyTestSupport.subWorkflowNode(
                "nest", Map.of("workflowId", wfId), List.of(children), NodeBuildContext.defaults("wf_parent"));
    }

    private static NodeBuildContext parentCtx() {
        return NodeBuildContext.defaults("wf_parent");
    }

    private static NodeSessionApi statefulSession(AtomicReference<Map<String, Object>> bucket) {
        return statefulSession(bucket, new AtomicReference<>(new HashMap<>()));
    }
    private static NodeSessionApi statefulSession(
            AtomicReference<Map<String, Object>> bucket, AtomicReference<Map<String, Object>> global) {
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.dumpState()).thenAnswer(inv -> new LinkedHashMap<>(bucket.get()));
        when(session.getState(any())).thenAnswer(inv -> {
            Object key = inv.getArgument(0);
            if (key == null) {
                return bucket.get();
            }
            return bucket.get().get(String.valueOf(key));
        });
        doAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> patch = inv.getArgument(0);
                    Map<String, Object> cur = new LinkedHashMap<>(bucket.get());
                    patch.forEach((k, v) -> {
                        if (v == null) {
                            cur.remove(k);
                        } else {
                            cur.put(k, v);
                        }
                    });
                    bucket.set(cur);
                    return null;
                })
                .when(session)
                .updateState(any());
        when(session.getGlobalState(any())).thenAnswer(inv -> {
            Object key = inv.getArgument(0);
            return global.get().get(String.valueOf(key));
        });
        doAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> patch = inv.getArgument(0);
                    Map<String, Object> cur = new LinkedHashMap<>(global.get());
                    patch.forEach((k, v) -> {
                        if (v == null) {
                            cur.remove(k);
                        } else {
                            cur.put(k, v);
                        }
                    });
                    global.set(cur);
                    return null;
                })
                .when(session)
                .updateGlobalState(any());
        return session;
    }

    @Nested
    class InterruptStateKeys {
        @Test
        void childInterruptStateKeysMatchPython() {
            assertThat(SessionStateIsolator.CHILD_INTERRUPT_STATE_KEYS)
                    .containsExactlyInAnyOrder("questioner_state", "flow_qa_state", "flow_input_state");
        }

        @Test
        void isChildInterruptDetectsHangAndFlags() {
            assertThat(FlowSubWorkflowNode.isChildInterrupt(Map.of("hangState", "INPUT_REQUIRED")))
                    .isTrue();
            assertThat(FlowSubWorkflowNode.isChildInterrupt(Map.of("should_interrupt", true))).isTrue();
            assertThat(FlowSubWorkflowNode.isChildInterrupt(Map.of("flowInputState", "user_interact")))
                    .isTrue();
            assertThat(FlowSubWorkflowNode.isChildInterrupt(Map.of("result", "ok"))).isFalse();
        }
    }

    @Nested
    class ParentChildInvoke {
        @Test
        void nestedInvokesChildAndReturnsUserFieldsWithDepth() {
            ComponentExecutable exec =
                    AssemblyTestSupport.subWorkflowNode(
                            "nest",
                            Map.of("workflowId", "child"),
                            childCtx ->
                                    List.of(
                                            oc(
                                                    "sv",
                                                    FlowSetVariableNode.fromConfigs(
                                                            "sv",
                                                            Map.of(
                                                                    "variableMapping",
                                                                    Map.of("result", "modified_by_sub")),
                                                            childCtx.variableScope(),
                                                            childCtx.workflowId())),
                                            oc(
                                                    "e",
                                                    FlowEndNode.fromConfigs(
                                                            "e",
                                                            Map.of("responseTemplate", "{{answer}}")))),
                            parentCtx());
            Map<String, Object> fields =
                    uf(exec.invoke(Map.of("userFields", Map.of("query", "standalone")), mock(NodeSessionApi.class),
                            null));
            assertThat(fields)
                    .containsEntry("result", "modified_by_sub")
                    .containsEntry("__nestingDepth__", 1)
                    .containsEntry("nestedWorkflowState", "end")
                    .containsEntry("should_interrupt", false);
        }

        @Test
        void nestingDepthExceededAtCreate() {
            NodeBuildContext deep = new NodeBuildContext("wf", 5, 5, null, c -> null, new InMemoryToolRegistry());
            assertThatThrownBy(() ->
                            AssemblyTestSupport.subWorkflowNode(
                                    "nest",
                                    Map.of("workflowId", "c"),
                                    List.of(
                                            oc(
                                                    "e",
                                                    FlowEndNode.fromConfigs(
                                                            "e",
                                                            Map.of("responseTemplate", "{{answer}}")))),
                                    deep))
                    .isInstanceOf(NodeExecutionException.class)
                    .satisfies(ex -> {
                        if (!(ex instanceof NodeExecutionException ne)) {
                            throw new AssertionError("expected NodeExecutionException");
                        }

                        assertThat(ne.causeCode()).isEqualTo(NodeCauseCode.NESTING_DEPTH_EXCEEDED);
                    });
        }

        @Test
        void childAbortPropagatesBareWorkflowAbortException() {
            ComponentExecutable exec =
                    nest("child", oc("ex", FlowExceptionNode.fromConfigs("ex", Map.of("message", "boom", "abort",
                            true))));
            assertThatThrownBy(() -> exec.invoke(Map.of("userFields", Map.of()), mock(NodeSessionApi.class), null))
                    .isInstanceOf(com.openjiuwen.studio.dsl.flowexception.WorkflowAbortException.class);
        }
    }

    @Nested
    class SessionIsolationAndInterrupt {
        @Test
        void restoresParentSessionStateAndDoesNotLeakChildVars() {
            AtomicReference<Map<String, Object>> bucket = new AtomicReference<>(new LinkedHashMap<>());
            bucket.get().put("parentOnly", "keep");
            NodeSessionApi session = statefulSession(bucket);

            NodeBuildContext childCtx = NodeBuildContext.defaults("child");
            ComponentExecutable exec =
                    nest(
                            "child",
                            oc(
                                    "sv",
                                    FlowSetVariableNode.fromConfigs(
                                            "sv",
                                            Map.of("variableMapping", Map.of("childLeak", 1)),
                                            childCtx.variableScope(),
                                            childCtx.workflowId())),
                            oc("e", FlowEndNode.fromConfigs("e", Map.of("responseTemplate", "{{answer}}"))));
            exec.invoke(Map.of("userFields", Map.of("q", "x")), session, null);
            assertThat(bucket.get()).containsEntry("parentOnly", "keep").doesNotContainKey("childLeak");
        }

        @Test
        void childInputInterruptBubblesAndResumeCompletes() {
            AtomicReference<Map<String, Object>> bucket = new AtomicReference<>(new HashMap<>());
            NodeSessionApi session = statefulSession(bucket);

            ComponentExecutable nestExec =
                    nest(
                            "child_input",
                            oc(
                                    "node_input",
                                    FlowInputNode.fromConfigs(
                                            "node_input",
                                            Map.of(
                                                    "userFields",
                                                    Map.of(
                                                            "inputs",
                                                            List.of(Map.of(
                                                                    "id",
                                                                    "name",
                                                                    "type",
                                                                    "string",
                                                                    "required",
                                                                    true)))))),
                            oc("e", FlowEndNode.fromConfigs("e", Map.of("responseTemplate", "{{answer}}"))));

            Map<String, Object> hang = uf(nestExec.invoke(Map.of("userFields", Map.of()), session, null));
            assertThat(hang.get("hangState")).isEqualTo("INPUT_REQUIRED");
            assertThat(hang.get("nestedWorkflowState")).isEqualTo("user_interact");
            assertThat(hang.get("should_interrupt")).isEqualTo(true);
            assertThat(bucket.get()).containsKey("flow_input_state");

            Map<String, Object> done =
                    uf(nestExec.invoke(Map.of("userFields", Map.of("name", "Kayla")), session, null));
            assertThat(done)
                    .containsEntry("name", "Kayla")
                    .containsEntry("nestedWorkflowState", "end")
                    .doesNotContainKey("inputReceived");
        }

        @Test
        void detectInterruptInSessionFromFlowInputState() {
            AtomicReference<Map<String, Object>> bucket = new AtomicReference<>(new LinkedHashMap<>());
            bucket.get()
                    .put(
                            "flow_input_state",
                            Map.of("status", "user_interact", "question", "请输入姓名"));
            NodeSessionApi session = statefulSession(bucket);
            assertThat(FlowSubWorkflowNode.detectInterruptInSession(session)).isTrue();
            bucket.set(Map.of("flow_input_state", Map.of("status", "start")));
            assertThat(FlowSubWorkflowNode.detectInterruptInSession(session)).isFalse();
        }

        @Test
        void childQuestionerInterruptPreservesInterruptKeysAndResumes() {
            AtomicReference<Map<String, Object>> bucket = new AtomicReference<>(new HashMap<>());
            NodeSessionApi session = statefulSession(bucket);

            ComponentExecutable nestExec =
                    nest(
                            "child_q",
                            oc(
                                    "q",
                                    FlowQuestionerNode.fromConfigs(
                                            "q",
                                            Map.of(
                                                    "questionContent",
                                                    "请输入城市",
                                                    "extractFieldsFromResponse",
                                                    false))),
                            oc("e", FlowEndNode.fromConfigs("e", Map.of("responseTemplate",
                                    "city={{USER_RESPONSE}}"))));

            Map<String, Object> hang = uf(nestExec.invoke(Map.of("userFields", Map.of()), session, null));
            assertThat(hang.get("hangState")).isEqualTo("INPUT_REQUIRED");
            assertThat(hang.get("nestedWorkflowState")).isEqualTo("user_interact");
            assertThat(bucket.get()).containsKey("questioner_state");

            Map<String, Object> resumeUf = new LinkedHashMap<>(hang);
            resumeUf.put("query", "上海");
            resumeUf.put("__single_debug_recovery__", true);
            Map<String, Object> done = uf(nestExec.invoke(Map.of("userFields", resumeUf), session, null));
            assertThat(done.get("nestedWorkflowState")).isEqualTo("end");
            assertThat(done.get("USER_RESPONSE")).isEqualTo("上海");
        }

        @Test
        void nestedStartReadsRequestVariablesFromGlobalState() {
            AtomicReference<Map<String, Object>> bucket = new AtomicReference<>(new HashMap<>());
            AtomicReference<Map<String, Object>> global = new AtomicReference<>(new HashMap<>());
            global.get().put("_REQUEST", Map.of("tenant", "t-req", "channel", "web"));
            global.get().put("_request", Map.of("tenant", "t-req", "channel", "web"));
            NodeSessionApi session = statefulSession(bucket, global);

            ComponentExecutable nestExec =
                    nest(
                            "child_req",
                            oc("start", FlowStartNode.fromConfigs("start", Map.of())),
                            oc(
                                    "e",
                                    FlowEndNode.fromConfigs(
                                            "e", Map.of("responseTemplate", "tenant={{tenant}} channel={{channel}}"))));

            Map<String, Object> done =
                    uf(nestExec.invoke(Map.of("userFields", Map.of("query", "hi")), session, null));
            assertThat(done)
                    .containsEntry("tenant", "t-req")
                    .containsEntry("channel", "web")
                    .containsEntry("nestedWorkflowState", "end");
            assertThat(String.valueOf(done.get("answer"))).contains("t-req").contains("web");
        }

        @Test
        void requestScope_bidirectionalSyncDropsChildOnlyKeys() {
            AtomicReference<Map<String, Object>> bucket = new AtomicReference<>(new HashMap<>());
            AtomicReference<Map<String, Object>> global = new AtomicReference<>(new HashMap<>());
            Map<String, Object> parentReq = new LinkedHashMap<>();
            parentReq.put("a", 1);
            parentReq.put("b", 2);
            global.get().put("_request", new LinkedHashMap<>(parentReq));
            global.get().put("_REQUEST", new LinkedHashMap<>(parentReq));
            NodeSessionApi session = statefulSession(bucket, global);

            NodeBuildContext childCtx = NodeBuildContext.defaults("child_sync");
            ComponentExecutable nestExec =
                    nest(
                            "child_sync",
                            oc(
                                    "sv",
                                    FlowSetVariableNode.fromConfigs(
                                            "sv",
                                            Map.of(
                                                    "variableMapping",
                                                    Map.of(
                                                            "${_request.a}",
                                                            99,
                                                            "${_request.child_temp}",
                                                            "only-child")),
                                            childCtx.variableScope(),
                                            childCtx.workflowId())),
                            oc("e", FlowEndNode.fromConfigs("e", Map.of("responseTemplate", "{{answer}}"))));

            Map<String, Object> childInputs = new LinkedHashMap<>();
            childInputs.put("userFields", Map.of("query", "x"));
            childInputs.put("_REQUEST", Map.of("b", 2));
            nestExec.invoke(childInputs, session, null);

            Map<String, Object> restored = SubRequestScope.readRequest(session);
            assertThat(restored).containsEntry("a", 99).containsEntry("b", 2);
            assertThat(restored).doesNotContainKey("child_temp");
        }
    }

    @Nested
    class NestedStream {
        @Test
        void stream_emitsChildFramesAndWorkflowEnd() {
            ComponentExecutable nestExec =
                    nest(
                            "child_stream",
                            oc("msg", FlowMessageNode.fromConfigs("msg", Map.of("template", "hello_{{name}}"))),
                            oc("e", FlowEndNode.fromConfigs("e", Map.of("responseTemplate", "{{result}}"))));

            List<Object> frames = new ArrayList<>();
            Iterator<Object> it =
                    nestExec.stream(Map.of("userFields", Map.of("name", "sub")), mock(NodeSessionApi.class), null);
            it.forEachRemaining(frames::add);

            assertThat(frames).isNotEmpty();
            assertThat(frames.stream()
                            .anyMatch(f -> f instanceof Map<?, ?> m
                                    && StudioStreamFrames.WORKFLOW_END.equals(String.valueOf(m.get("type")))))
                    .isTrue();
            boolean hasHello = frames.stream().anyMatch(f -> {
                if (!(f instanceof Map<?, ?> m)) {
                    return false;
                }
                Object data = m.get("data");
                return data instanceof Map<?, ?> d && String.valueOf(d.get("answer")).contains("hello_sub");
            });
            assertThat(hasHello).isTrue();
        }
    }

    @Nested
    class AliasAndResolver {
        @Test
        void workflowCompositeAliasCreatesNested() {
            ComponentExecutable exec =
                    nest(
                            "c",
                            oc(
                                    "e",
                                    FlowEndNode.fromConfigs(
                                            "e", Map.of("responseTemplate", "{{answer}}"))));
            assertThat(uf(exec.invoke(Map.of("userFields", Map.of("x", 1)), mock(NodeSessionApi.class), null)))
                    .containsEntry("nestedWorkflowState", "end");
        }

        @Test
        void nullResolverIsRefInvalid() {
            NodeBuildContext ctx = NodeBuildContext.defaults("wf");
            assertThatThrownBy(() -> ctx.subWorkflowResolver().resolve(Map.of("workflowId", "missing")))
                    .isInstanceOf(NodeExecutionException.class)
                    .satisfies(ex -> {
                        if (!(ex instanceof NodeExecutionException nex)) {
                            throw new AssertionError("expected NodeExecutionException");
                        }
                        assertThat(nex.causeCode()).isEqualTo(NodeCauseCode.SUBWORKFLOW_REF_INVALID);
                    });
        }
    }

    @Nested
    class SanitizeAndInteractiveInput {
        @Test
        void sanitizeMessageMasksSecretsLikePython() {
            assertThat(SanitizeMessage.sanitize("secret key: abc123 password: p@ss api key: KKK"))
                    .isEqualTo("secret key: *** password: *** api key: ***");
            assertThat(SanitizeMessage.sanitize("Access Token: tok-1")).isEqualTo("Access Token: ***");
            assertThat(SanitizeMessage.sanitize(null)).isEmpty();
        }

        @Test
        void interactiveInputResumeUnwrapsIntoChildUserFields() {
            AtomicReference<Map<String, Object>> bucket = new AtomicReference<>(new HashMap<>());
            bucket.get()
                    .put(
                            "flow_input_state",
                            Map.of("status", "user_interact", "question", "请输入姓名"));
            NodeSessionApi session = statefulSession(bucket);

            ComponentExecutable nestExec =
                    nest(
                            "child_input",
                            oc(
                                    "node_input",
                                    FlowInputNode.fromConfigs(
                                            "node_input",
                                            Map.of(
                                                    "userFields",
                                                    Map.of(
                                                            "inputs",
                                                            List.of(Map.of(
                                                                    "id",
                                                                    "name",
                                                                    "type",
                                                                    "string",
                                                                    "required",
                                                                    true)))))),
                            oc("e", FlowEndNode.fromConfigs("e", Map.of("responseTemplate", "{{answer}}"))));

            InteractiveInput resume = new InteractiveInput("name: Kayla");
            Map<String, Object> done =
                    uf(nestExec.invoke(Map.of("userFields", Map.of(), "interactiveInput", resume), session, null));
            assertThat(done)
                    .containsEntry("name", "Kayla")
                    .containsEntry("nestedWorkflowState", "end")
                    .doesNotContainKey("inputReceived");
        }

        /**
         * I2 regression: a parent field of the same name, still riding on the resume payload, must
         * not shadow the answer the user actually gave. The text carrier is the user's reply, so it
         * wins over the stale field-map entry.
         */
        @Test
        void interactiveInputReplyWinsOverSameNamedParentField() {
            AtomicReference<Map<String, Object>> bucket = new AtomicReference<>(new HashMap<>());
            bucket.get()
                    .put(
                            "flow_input_state",
                            Map.of("status", "user_interact", "question", "请输入姓名"));
            NodeSessionApi session = statefulSession(bucket);

            ComponentExecutable nestExec =
                    nest(
                            "child_input",
                            oc(
                                    "node_input",
                                    FlowInputNode.fromConfigs(
                                            "node_input",
                                            Map.of(
                                                    "userFields",
                                                    Map.of(
                                                            "inputs",
                                                            List.of(Map.of(
                                                                    "id",
                                                                    "name",
                                                                    "type",
                                                                    "string",
                                                                    "required",
                                                                    true)))))),
                            oc("e", FlowEndNode.fromConfigs("e", Map.of("responseTemplate", "{{answer}}"))));

            InteractiveInput resume = new InteractiveInput("name: 新值");
            Map<String, Object> done = uf(nestExec.invoke(
                    Map.of("userFields", Map.of("name", "旧值"), "interactiveInput", resume), session, null));
            assertThat(done).containsEntry("name", "新值").containsEntry("nestedWorkflowState", "end");
        }
    }

    @Nested
    class CoreSubWorkflowPath {
        @Test
        void useCoreSubWorkflowFlagRunsThroughSubWorkflowComponent() {
            ComponentExecutable exec =
                    AssemblyTestSupport.subWorkflowNode(
                            "nest",
                            Map.of("workflowId", "child", "useCoreSubWorkflow", true),
                            childCtx ->
                                    List.of(
                                            oc(
                                                    "sv",
                                                    FlowSetVariableNode.fromConfigs(
                                                            "sv",
                                                            Map.of(
                                                                    "variableMapping",
                                                                    Map.of("result", "via_core")),
                                                            childCtx.variableScope(),
                                                            childCtx.workflowId())),
                                            oc(
                                                    "e",
                                                    FlowEndNode.fromConfigs(
                                                            "e",
                                                            Map.of("responseTemplate", "{{answer}}")))),
                            parentCtx());
            assertThat(exec).isInstanceOf(FlowSubWorkflowNode.class);
            if (!(exec instanceof FlowSubWorkflowNode nested)) {
                throw new AssertionError("expected FlowSubWorkflowNode");
            }

            assertThat(nested.coreComponent()).isNotNull();

            WorkflowSession wf =
                    new WorkflowSession("parent-wf", null, null, InMemoryState.create(), null);
            NodeSessionApi session = new NodeSessionApi(new NodeSession(wf, "nest"));
            Map<String, Object> fields =
                    uf(exec.invoke(Map.of("userFields", Map.of("query", "q")), session, null));
            assertThat(fields)
                    .containsEntry("result", "via_core")
                    .containsEntry("nestedWorkflowState", "end")
                    .containsEntry("__nestingDepth__", 1);
        }
    }
}

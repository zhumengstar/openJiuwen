/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.nodes.FlowBranchNode;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowMessageNode;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;
import com.openjiuwen.studio.dsl.questioner.QuestionerConfig;
import com.openjiuwen.studio.dsl.questioner.QuestionerEngine;
import com.openjiuwen.studio.dsl.questioner.QuestionerState;
import com.openjiuwen.studio.dsl.testsupport.AssemblyTestSupport;
import com.openjiuwen.studio.dsl.testsupport.LinearWorkflowTestSupport;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Enabled mock ports for previously deferred Python cases (#29/#30/#32/#36).
 *
 * <p>LLM/card/plugin 真网 mock 见 {@link WorkflowNodeLlmMockCasesTest}.
 *
 * @since 2026-08-26
 */

class WorkflowNodeDeferredParityCasesTest {
@SuppressWarnings("unchecked")
    private static Map<String, Object> uf(Object invokeOut) {
        Map<String, Object> out = (Map<String, Object>) invokeOut;
        Object user = out.get("userFields");
        if (user instanceof Map<?, ?>) {
            return (Map<String, Object>) user;
        }
        return out;
    }

    /**
     * Mirrors Python {@code commit_user_inputs} writing {@code query} into session global state.
     *
     * @param query query
     * @return result
     * @since 0.1.0
     */

    private static NodeSessionApi sessionWithGlobalQuery(String query) {
        NodeSessionApi session = mock(NodeSessionApi.class);
        when(session.getGlobalState("query")).thenReturn(query);
        return session;
    }

    private static NodeSessionApi statefulSession(AtomicReference<Map<String, Object>> bucket) {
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
        return session;
    }

    /**
     * * * #29 test_case_llm_react_multy_tools_010 — simplified Start→Message echo→End.
     */
    @Nested
    class ReactToolsSimplified {
        @Test
        void test_case_llm_react_multy_tools_010_messageEchoEnd() {
            List<? extends com.openjiuwen.core.workflow.ComponentExecutable> wf = List.of(
                            FlowStartNode.fromConfigs("start", Map.of()),
                            FlowMessageNode.fromConfigs("message", Map.of("template", "{{query}}")),
                            FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "气温20度")));
            String userQuery = "今天天气怎么样";
            Map<String, Object> out = LinearWorkflowTestSupport.executeLinear(wf,
                    NodeBuildContext.defaults("react_tools").variableScope(),
                    new LinearWorkflowTestSupport.ExecInputs(
                            Map.of("userFields", Map.of("query", userQuery)),
                            sessionWithGlobalQuery(userQuery),
                            null));
            Map<String, Object> fields = uf(out);
            // End.responseTemplate overwrites answer/result; message echo lives in query + prior result merge
            assertThat(fields).containsEntry("query", "今天天气怎么样");
            assertThat(String.valueOf(fields.get("answer"))).isEqualTo("气温20度");
            assertThat(fields.get("__terminal__")).isEqualTo(true);

            ComponentExecutable msg = FlowMessageNode.fromConfigs("message", Map.of("template", "{{query}}"));
            assertThat(String.valueOf(uf(msg.invoke(
                                    Map.of("userFields", Map.of("query", "今天天气怎么样")),
                                    mock(NodeSessionApi.class),
                                    null))
                            .get("result")))
                    .contains("今天天气怎么样");
        }
    }

    /**
     * * * * #30 test_case_loop_multi_condition_logic_or — numLoop + Message {{index}} + OR breakCondition.
     */
    @Nested
    class LoopMultiConditionOr {
        @Test
        void test_case_loop_multi_condition_logic_or_numLoopMessage() {
            ComponentExecutable loop = AssemblyTestSupport.loopNodeWithLegacyBody("loop", Map.of(
                                    "loop_type",
                                    "number",
                                    "loop_number",
                                    5,
                                    "loopBody",
                                    List.of(Map.of(
                                            "id",
                                            "msg",
                                            "type",
                                            "jiuwen.message",
                                            "configs",
                                            Map.of("template", "循环第{{index}}次"))),
                                    "output_schema",
                                    Map.of("text", "result")), NodeBuildContext.defaults("wf_loop_or"));
            Map<String, Object> fields =
                    uf(loop.invoke(Map.of("userFields", Map.of("query", "你好")), mock(NodeSessionApi.class), null));
            assertThat(fields.get("loopCount")).isEqualTo(5);
            assertThat(fields.get("text"))
                    .isEqualTo(List.of("循环第0次", "循环第1次", "循环第2次", "循环第3次", "循环第4次"));
        }

        @Test
        void breakCondition_orExpressionStopsEarly() {
            // OR: break when total>=3 OR flag==1; seed flag never set → breaks on total>=3
            Map<String, Object> cfg = new LinkedHashMap<>();
            cfg.put("loop_number", 10);
            cfg.put("intermediate_var", Map.of("total", 0, "flag", 0));
            cfg.put("breakCondition", "(${total} >= 3) || (${flag} == 1)");
            cfg.put(
                    "loopBody",
                    List.of(
                            Map.of(
                                    "id",
                                    "msg",
                                    "type",
                                    "jiuwen.message",
                                    "configs",
                                    Map.of("template", "round_{{total}}")),
                            Map.of(
                                    "id",
                                    "upd",
                                    "type",
                                    "jiuwen.setVariable",
                                    "configs",
                                    Map.of(
                                            "variableMapping",
                                            Map.of("total", 0),
                                            "operatorMapping",
                                            Map.of("total", "increment")))));
            cfg.put("output_schema", Map.of("text", "result"));
            ComponentExecutable loop =
                    AssemblyTestSupport.loopNodeWithLegacyBody("loop", cfg, NodeBuildContext.defaults("wf"));
            Map<String, Object> fields = uf(loop.invoke(Map.of("userFields",
                    Map.of()), mock(NodeSessionApi.class), null));
            assertThat(fields.get("text")).isEqualTo(List.of("round_0", "round_1", "round_2"));
            assertThat(fields.get("loopCount")).isEqualTo(3);
        }
    }

    /**
     * * * #32 test_questioner_ssq — multi-field hang / partial resume / complete → End.
     */
    @Nested
    class QuestionerSsq {
        private static List<Map<String, Object>> ssqFields() {
            return List.of(
                    Map.of("fieldName", "tel", "cnFieldName", "电话号码", "type", "string", "required", true),
                    Map.of("fieldName", "time", "cnFieldName", "故障发生时间", "type", "string", "required", true),
                    Map.of("fieldName", "switch", "cnFieldName", "移动开关", "type", "string", "required", true),
                    Map.of("fieldName", "signals", "cnFieldName", "车机端显示信号", "type", "string", "required", true),
                    Map.of("fieldName", "flow_rate", "cnFieldName", "车机端剩余流量", "type", "string", "required", true));
        }

        @Test
        void test_questioner_ssq_multiFieldHangPartialThenComplete() {
            AtomicReference<Map<String, Object>> bucket = new AtomicReference<>(new HashMap<>());
            NodeSessionApi session = statefulSession(bucket);

            // R1: start → hang asking for fields
            QuestionerEngine startEng = createSsqQuestioner(Map.of());
            Map<String, Object> hang = startEng.invoke(Map.of("query", "车机故障"), session);
            assertThat(hang.get("hangState")).isEqualTo("INPUT_REQUIRED");
            assertThat(String.valueOf(hang.get("question"))).contains("电话");

            // R2: partial extract → still hang
            QuestionerEngine partialEng = createSsqQuestioner(Map.of("tel", "10000", "time", "十点"));
            Map<String, Object> mid = partialEng.invoke(
                    ssqResumeInput("电话号码是10000，故障发生在十点", bucket), session);
            assertThat(mid.get("hangState")).isEqualTo("INPUT_REQUIRED");
            // Python clears key_fields on continue-ask; partial extract lives in session state.
            @SuppressWarnings("unchecked")
            Map<String, Object> st2 = (Map<String, Object>) bucket.get().get(QuestionerState.KEY);
            @SuppressWarnings("unchecked")
            Map<String, Object> extracted2 = (Map<String, Object>) st2.get("extracted_key_fields");
            assertThat(extracted2).containsEntry("tel", "10000").containsEntry("time", "十点");
            assertThat(String.valueOf(mid.get("question"))).containsAnyOf("开关", "信号", "流量");

            // R3: remaining fields → answered → End template
            QuestionerEngine fullEng = createSsqQuestioner(Map.of(
                    "tel", "10000",
                    "time", "十点",
                    "switch", "开启",
                    "signals", "有",
                    "flow_rate", "有"));
            Map<String, Object> done = fullEng.invoke(
                    ssqResumeInput("移动开关开启，车机端有显示信号，车机端有剩余流量", bucket), session);
            assertThat(done.get("questionerState")).isEqualTo("answered");
            assertThat(done)
                    .containsEntry("tel", "10000")
                    .containsEntry("switch", "开启")
                    .containsEntry("flow_rate", "有");

            ComponentExecutable end = createSsqEndNode();
            Map<String, Object> endOut = uf(end.invoke(Map.of("userFields", done), session, null));
            assertThat(String.valueOf(endOut.get("answer")))
                    .contains("10000")
                    .contains("开启")
                    .contains("flow=有");
        }

        private QuestionerEngine createSsqQuestioner(Map<String, Object> mockExtractedFields) {
            return new QuestionerEngine(
                    "ssq",
                    QuestionerConfig.fromNodeConfigs(Map.of(
                            "extractFieldsFromResponse",
                            true,
                            "fieldNames",
                            ssqFields(),
                            "maxResponse",
                            5,
                            "mockExtractedFields",
                            mockExtractedFields)));
        }

        private static Map<String, Object> ssqResumeInput(
                String query, AtomicReference<Map<String, Object>> bucket) {
            Map<String, Object> in = new LinkedHashMap<>();
            in.put("query", query);
            in.put("__single_debug_recovery__", true);
            in.put(QuestionerState.KEY, bucket.get().get(QuestionerState.KEY));
            return in;
        }

        private ComponentExecutable createSsqEndNode() {
            return FlowEndNode.fromConfigs("end", Map.of(
                                    "responseTemplate",
                                    "tel={{tel}} time={{time}} switch={{switch}} "
                                            + "signals={{signals}} flow={{flow_rate}}"));
        }
    }

    /**
     * * * #36 test_case_workflow_mult_loop_common_002 — Branch then Loop body (simplified mock).
     */
    @Nested
    class MultLoopBranch {
        @Test
        void test_case_workflow_mult_loop_common_002_branchThenLoop() {
            ComponentExecutable branch = createMultLoopBranchNode();

            @SuppressWarnings("unchecked")
            Map<String, Object> ifOut = (Map<String, Object>)
                    branch.invoke(
                            Map.of("userFields", Map.of("query", "你好")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            assertThat(ifOut.get("branchId")).isEqualTo("loop_if");

            ComponentExecutable loopIf = createLoopIfNode();
            Map<String, Object> ifFields =
                    uf(loopIf.invoke(Map.of("userFields", Map.of("query", "你好")), mock(NodeSessionApi.class), null));
            assertThat(ifFields.get("age1")).isEqualTo(List.of(222, 222));
            assertThat(ifFields.get("loopCount")).isEqualTo(2);

            @SuppressWarnings("unchecked")
            Map<String, Object> defOut = (Map<String, Object>)
                    branch.invoke(
                            Map.of("userFields", Map.of("query", "菠菜有什么营养成分")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            // Python branch.py:72/76 — the condition-less default lane reports the
            // literal "default", not its declared id (#406 M3 I1).
            assertThat(defOut.get("branchId")).isEqualTo("default");

            ComponentExecutable loopDef = createLoopDefaultNode();
            Map<String, Object> defFields = uf(loopDef.invoke(
                    Map.of("userFields", Map.of("query", "菠菜有什么营养成分")), mock(NodeSessionApi.class), null));
            assertThat(defFields.get("age1")).isEqualTo(List.of(222222));
            assertThat(defFields.get("__terminal__")).isNull();

            ComponentExecutable end = createMultLoopEndNode();
            // age1 is a list from loop collectors — template stringifies it
            Map<String, Object> endUf = new LinkedHashMap<>(defFields);
            endUf.put("age1", 222222);
            Map<String, Object> endOut = uf(end.invoke(Map.of("userFields", endUf), mock(NodeSessionApi.class), null));
            assertThat(String.valueOf(endOut.get("answer"))).contains("222222");
        }

        private ComponentExecutable createMultLoopBranchNode() {
            return FlowBranchNode.fromConfigs("branch", Map.of(
                                    "branches",
                                    List.of(
                                            Map.of(
                                                    "branchId",
                                                    "loop_if",
                                                    "condition",
                                                    "('你好' in ${query})"),
                                            Map.of("branchId", "loop_default", "isDefault", true))));
        }

        private ComponentExecutable createLoopIfNode() {
            return AssemblyTestSupport.loopNodeWithLegacyBody("loop_if", Map.of(
                                    "loop_number",
                                    2,
                                    "intermediate_var",
                                    Map.of("age1", 0, "age2", 0),
                                    "loopBody",
                                    List.of(Map.of(
                                            "id",
                                            "sv",
                                            "type",
                                            "jiuwen.setVariable",
                                            "configs",
                                            Map.of(
                                                    "variableMapping",
                                                    Map.of("age1", 222, "age2", 111)))),
                                    "output_schema",
                                    Map.of("age1", "age1", "age2", "age2")), NodeBuildContext.defaults("mult_loop"));
        }

        private ComponentExecutable createLoopDefaultNode() {
            return AssemblyTestSupport.loopNodeWithLegacyBody("loop_default", Map.of(
                                    "loop_number",
                                    1,
                                    "loopBody",
                                    List.of(Map.of(
                                            "id",
                                            "sv",
                                            "type",
                                            "jiuwen.setVariable",
                                            "configs",
                                            Map.of(
                                                    "variableMapping",
                                                    Map.of("age1", 222222, "age2", 111111)))),
                                    "output_schema",
                                    Map.of("age1", "age1")), NodeBuildContext.defaults("mult_loop"));
        }

        private ComponentExecutable createMultLoopEndNode() {
            return FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "age1={{age1}}"));
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.adapter.StudioStreamFrames;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowMessageNode;
import com.openjiuwen.studio.dsl.nodes.FlowSetVariableNode;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;
import com.openjiuwen.studio.dsl.testsupport.AssemblyTestSupport;
import com.openjiuwen.studio.dsl.testsupport.LinearWorkflowTestSupport;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Java port of {@code test_start_end_components.py} — End template/stream/struct,
 * setVariable+message linear chain, nested memory via {@code FlowSubWorkflowNode}.
 *
 * @since 2026-08-26
 */

class WorkflowNodeStartEndCasesTest {
@SuppressWarnings("unchecked")
    private static Map<String, Object> uf(Object invokeOut) {
        Map<String, Object> out = (Map<String, Object>) invokeOut;
        Object user = out.get("userFields");
        if (user instanceof Map<?, ?>) {
            return (Map<String, Object>) user;
        }
        return out;
    }

    @Test
    void test_end_stream_output() {
        ComponentExecutable end = FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "Hello {{name}}!",
                "stream_output", true));
        Iterator<Object> frames =
                end.stream(Map.of("userFields", Map.of("name", "World")), mock(NodeSessionApi.class), null);
        List<Object> collected = new ArrayList<>();
        frames.forEachRemaining(collected::add);
        assertThat(collected).isNotEmpty();
        boolean hasWorkflowEnd = collected.stream().anyMatch(f -> {
            if (!(f instanceof Map<?, ?> m)) {
                return false;
            }
            return StudioStreamFrames.WORKFLOW_END.equals(String.valueOf(m.get("type")));
        });
        assertThat(hasWorkflowEnd).isTrue();
        boolean hasAnswer = collected.stream().anyMatch(f -> {
            if (!(f instanceof Map<?, ?> m)) {
                return false;
            }
            Object data = m.get("data");
            return data instanceof Map<?, ?> d && String.valueOf(d.get("answer")).contains("Hello World");
        });
        assertThat(hasAnswer).isTrue();
    }

    @Test
    void test_end_structured_output() {
        ComponentExecutable end = FlowEndNode.fromConfigs("end", Map.of(
                                "responseTemplate",
                                "Hello {{name}}!",
                                "enable_struct_message",
                                true,
                                "struct_output_template",
                                "{\"greeting\": \"{{_NODE_OUTPUT}}\", \"user\": \"{{name}}\"}"));
        Map<String, Object> fields =
                uf(end.invoke(Map.of("userFields", Map.of("name", "Alice")), mock(NodeSessionApi.class), null));
        assertThat(fields.get("__terminal__")).isEqualTo(true);
        assertThat(String.valueOf(fields.get("origin_answer"))).contains("Hello Alice");
        assertThat(String.valueOf(fields.get("struct_answer")))
                .contains("Alice")
                .contains("Hello Alice");
        assertThat(String.valueOf(fields.get("answer"))).contains("Alice");
    }

    @Test
    void test_set_variable_then_message_linear() {
        NodeBuildContext ctx = NodeBuildContext.defaults("wf_sv_msg");
        List<? extends ComponentExecutable> wf = List.of(
                FlowStartNode.fromConfigs("start", Map.of()),
                FlowSetVariableNode.fromConfigs(
                        "sv",
                        Map.of("variableMapping", Map.of("test_mem", "aaa")),
                        ctx.variableScope(),
                        ctx.workflowId()),
                FlowMessageNode.fromConfigs("msg", Map.of("template", "mem={{test_mem}}")),
                FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "{{result}}")));
        Map<String, Object> out = LinearWorkflowTestSupport.executeLinear(
                wf,
                ctx.variableScope(),
                new LinearWorkflowTestSupport.ExecInputs(
                        Map.of("userFields", Map.of("query", "你好")),
                        mock(NodeSessionApi.class),
                        mock(ModelContext.class)));
        Map<String, Object> fields = uf(out);
        assertThat(fields).containsEntry("test_mem", "aaa");
        assertThat(String.valueOf(fields.get("result"))).contains("mem=aaa");
        assertThat(fields.get("__terminal__")).isEqualTo(true);
    }

    @Test
    void test_sub_workflow_standalone_via_nested_handler() {
        NodeBuildContext parentCtx = NodeBuildContext.defaults("parent_wf");
        ComponentExecutable nest =
                AssemblyTestSupport.subWorkflowNode(
                        "workflowComposite",
                        Map.of("workflowId", "sub_flow"),
                        childCtx -> List.of(
                                new com.openjiuwen.studio.dsl.adapter.control.StudioSubWorkflowAssembler.OrderedChild(
                                        "sub_start", FlowStartNode.fromConfigs("sub_start", Map.of())),
                                new com.openjiuwen.studio.dsl.adapter.control.StudioSubWorkflowAssembler.OrderedChild(
                                        "variable_modify",
                                        FlowSetVariableNode.fromConfigs(
                                                "variable_modify",
                                                Map.of("variableMapping", Map.of("sub_mem", "ccc2")),
                                                childCtx.variableScope(),
                                                childCtx.workflowId())),
                                new com.openjiuwen.studio.dsl.adapter.control.StudioSubWorkflowAssembler.OrderedChild(
                                        "sub_end",
                                        FlowEndNode.fromConfigs("sub_end", Map.of("responseTemplate", "{{sub_mem}}")))),
                        parentCtx);
        Map<String, Object> fields = uf(nest.invoke(
                Map.of("userFields", Map.of("input", "123")),
                mock(NodeSessionApi.class),
                mock(ModelContext.class)));
        assertThat(fields).containsEntry("sub_mem", "ccc2");
        assertThat(String.valueOf(fields.get("answer"))).contains("ccc2");
        assertThat(fields.get("__terminal__")).isEqualTo(true);
    }

    @Test
    void test_parent_child_workflow_variable_propagation() {
        NodeBuildContext parentCtx = NodeBuildContext.defaults("parent_wf");
        List<? extends ComponentExecutable> parent = List.of(
                FlowStartNode.fromConfigs("start", Map.of()),
                FlowSetVariableNode.fromConfigs(
                        "set_variable",
                        Map.of("variableMapping", Map.of("test_mem", "parent_val")),
                        parentCtx.variableScope(),
                        parentCtx.workflowId()),
                FlowMessageNode.fromConfigs("message", Map.of("template", "parent={{test_mem}}")),
                AssemblyTestSupport.subWorkflowNode(
                        "workflowComposite",
                        Map.of("workflowId", "sub_flow"),
                        childCtx -> List.of(
                                new com.openjiuwen.studio.dsl.adapter.control.StudioSubWorkflowAssembler.OrderedChild(
                                        "sub_start", FlowStartNode.fromConfigs("sub_start", Map.of())),
                                new com.openjiuwen.studio.dsl.adapter.control.StudioSubWorkflowAssembler.OrderedChild(
                                        "variable_modify",
                                        FlowSetVariableNode.fromConfigs(
                                                "variable_modify",
                                                Map.of("variableMapping", Map.of("sub_mem", "ccc2")),
                                                childCtx.variableScope(),
                                                childCtx.workflowId())),
                                new com.openjiuwen.studio.dsl.adapter.control.StudioSubWorkflowAssembler.OrderedChild(
                                        "sub_end",
                                        FlowEndNode.fromConfigs("sub_end", Map.of("responseTemplate", "{{sub_mem}}")))),
                        parentCtx),
                FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "parent={{test_mem}} sub={{sub_mem}}")));
        Map<String, Object> out = LinearWorkflowTestSupport.executeLinear(
                parent,
                parentCtx.variableScope(),
                new LinearWorkflowTestSupport.ExecInputs(
                        Map.of("userFields", Map.of("query", "你好")),
                        mock(NodeSessionApi.class),
                        mock(ModelContext.class)));
        Map<String, Object> fields = uf(out);
        assertThat(fields).containsEntry("test_mem", "parent_val");
        assertThat(fields).containsEntry("sub_mem", "ccc2");
        // H11: userFields keeps upstream answer from sub_end; rendered text lives on metadata.answer
        assertThat(String.valueOf(out.get("answer"))).contains("parent_val").contains("ccc2");
        assertThat(fields.get("__terminal__")).isEqualTo(true);
    }
}

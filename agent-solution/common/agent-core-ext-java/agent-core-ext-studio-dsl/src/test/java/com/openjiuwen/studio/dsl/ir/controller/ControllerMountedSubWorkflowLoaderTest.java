/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;
import com.openjiuwen.studio.dsl.ir.IrWorkflowGraphAssembler;
import com.openjiuwen.studio.dsl.ir.StudioIrSdk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * FEAT-031 §7 控制器挂载路径的子工作流装配回归：挂载工作流里的 {@code workflowComposite}
 * 子流经 {@code ControllerConfig → WorkflowContext} 携带的 childIrLoader（挂载期由 bundle
 * irSource 派生）在运行时装配——不得退化为 {@code SkippedSubWorkflowComponent}
 * （装配期 WARN、执行期 {@code IR_SUBWORKFLOW_MISSING}）。
 *
 * <p>反向用例固定「loader 未注入 = 旧行为」：子流节点保持 skip 占位。</p>
 *
 * @since 0.1.3
 */
class ControllerMountedSubWorkflowLoaderTest {
    private static final String CANARY = "controller-mounted-child-canary";
    private static final String ROOT_AGENT_ID = "root";
    private static final String PARENT_WF_ID = "wf-parent";
    private static final String CHILD_ID = "j-child";
    private static final String PARENT_IR_PATH = "workflow/ir/wf-parent/wf-parent_1726123456789.json";
    private static final String CHILD_IR_PATH = "workflow/ir/j-child/j-child_1726123456789.json";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path bundleDir;

    @Test
    void mountedSubWorkflowAssemblesThroughContextLoader() throws IOException {
        writeBundle();
        ControllerIrAssembleResult result = StudioIrSdk.loadAgentGroupFromBundleResult(
                bundleDir, ROOT_AGENT_ID, ControllerIrAssembleContext.builder().build(), null);

        ControllerConfig controllerConfig = result.groupConfig().getMainAgent().getControllerConfig();
        assertThat(controllerConfig.getChildIrLoader()).as("挂载期派生 childIrLoader").isNotNull();
        assertThat(controllerConfig.getChildIrLoader().apply(CHILD_IR_PATH))
                .as("loader 按 manifest key 解析 bundle 子流 IR")
                .isNotEmpty();

        ContextManager manager = new ContextManager(controllerConfig);
        WorkflowContext wfContext = manager.getWorkflowContextById(PARENT_WF_ID, WorkflowType.GENERAL);
        assertThat(wfContext).as("GENERAL 槽位上下文").isNotNull();
        assertThat(wfContext.getChildIrLoader()).as("loader 随上下文下发到运行时").isNotNull();

        Workflow workflow = new IrWorkflowGraphAssembler(IrModelMapping.empty()).assemble(wfContext);
        WorkflowOutput out = workflow.invoke(Map.of("query", "hello"), session(), null);

        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(String.valueOf(out.getResult()))
                .as("父流 End 消费子流 responseContent——子流必须被真正装配执行")
                .contains(CANARY);
    }

    @Test
    void withoutLoaderSubWorkflowKeepsSkipPlaceholder() throws IOException {
        writeBundle();
        ControllerIrAssembleResult result = StudioIrSdk.loadAgentGroupFromBundleResult(
                bundleDir, ROOT_AGENT_ID, ControllerIrAssembleContext.builder().build(), null);
        ContextManager manager = new ContextManager(
                result.groupConfig().getMainAgent().getControllerConfig());
        WorkflowContext wfContext = manager.getWorkflowContextById(PARENT_WF_ID, WorkflowType.GENERAL);
        // 反向：未注入 loader（旧行为）——装配期 WARN + skip 占位，执行到该节点才失败
        wfContext.setChildIrLoader(null);

        Workflow workflow = new IrWorkflowGraphAssembler(IrModelMapping.empty()).assemble(wfContext);
        Throwable thrown = catchThrowable(() -> workflow.invoke(Map.of("query", "hello"), session(), null));

        assertThat(thrown).isNotNull();
        assertThat(causeChain(thrown))
                .as("skip 占位执行期抛 IR_SUBWORKFLOW_MISSING")
                .contains("sub-workflow was skipped at assemble time");
    }

    private static WorkflowSession session() {
        return new WorkflowSession("sit-controller-child-loader", null, null, InMemoryState.create(), null);
    }

    private static String causeChain(Throwable thrown) {
        StringBuilder messages = new StringBuilder();
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            messages.append(t.getMessage()).append('\n');
        }
        return messages.toString();
    }

    private void writeBundle() throws IOException {
        Files.createDirectories(bundleDir.resolve("ir"));
        Files.writeString(bundleDir.resolve("ir/root.json"), MAPPER.writeValueAsString(rootIr()));
        Files.writeString(bundleDir.resolve("ir/parent.json"), MAPPER.writeValueAsString(parentIr()));
        Files.writeString(bundleDir.resolve("ir/child.json"), MAPPER.writeValueAsString(childIr()));
        Files.writeString(bundleDir.resolve("manifest.json"),
                "{\"irPathToLocal\":{\"agent/ir/root/root.json\":\"ir/root.json\","
                        + "\"" + PARENT_IR_PATH + "\":\"ir/parent.json\","
                        + "\"" + CHILD_IR_PATH + "\":\"ir/child.json\"},"
                        + "\"modelMapping\":\"model-mapping.json\"}");
        Files.writeString(bundleDir.resolve("model-mapping.json"),
                "{\"schemaVersion\":\"1\",\"models\":{}}");
    }

    /**
     * 根 Agent IR：GENERAL 槽位挂载含 workflowComposite 的父工作流。
     *
     * @return 根 Agent IR Map
     */
    private static Map<String, Object> rootIr() {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("mode", "Controller");
        configs.put("maxIteration", 20);
        configs.put("sysPromptTemplate", "");
        configs.put("workflows", List.of(Map.of(
                "id", PARENT_WF_ID, "name", "父工作流", "ir_path", PARENT_IR_PATH)));
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schemaVersion", "0.6.0");
        root.put("agentId", ROOT_AGENT_ID);
        root.put("agentVersion", "0.6.0");
        root.put("agentName", "根");
        root.put("description", "d");
        root.put("configs", configs);
        return root;
    }

    /**
     * 父工作流：start → workflowComposite（引用 bundle 子流）→ end 读 responseContent。
     *
     * @return 父工作流 IR Map
     */
    private static Map<String, Object> parentIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", PARENT_WF_ID);
        ir.put("workflowName", PARENT_WF_ID);
        ir.put("components", List.of(queryStart(), compositeNode(), endNode("${node_subworkflow.responseContent}")));
        ir.put("connections", List.of(
                edge("node_start", "node_subworkflow"), edge("node_subworkflow", "node_end")));
        return ir;
    }

    /**
     * 子工作流：start → message（固定 canary）→ end。
     *
     * @return 子工作流 IR Map
     */
    private static Map<String, Object> childIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", CHILD_ID);
        ir.put("workflowName", CHILD_ID);
        ir.put("components", List.of(queryStart(), messageNode(), endNode("${node_echo.result}")));
        ir.put("connections", List.of(edge("node_start", "node_echo"), edge("node_echo", "node_end")));
        return ir;
    }

    private static Map<String, Object> queryStart() {
        Map<String, Object> query = Map.of("sourceType", "input", "id", "query", "type", "string");
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_start");
        n.put("type", "jiuwen.start");
        n.put("configs", Map.of(
                "systemFields", Map.of("inputs", List.of(query), "outputs", List.of(query)),
                "userFields", Map.of("inputs", List.of(), "outputs", List.of())));
        n.put("inputs", Map.of("systemFields", Map.of("query", ""), "userFields", Map.of()));
        n.put("outputs", Map.of("systemFields", Map.of("query", ""), "userFields", Map.of()));
        return n;
    }

    private static Map<String, Object> compositeNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_subworkflow");
        n.put("type", "jiuwen.workflowComposite");
        n.put("configs", Map.of("reference", Map.of("path", CHILD_IR_PATH, "id", CHILD_ID)));
        n.put("inputs", Map.of());
        n.put("outputs", Map.of());
        return n;
    }

    private static Map<String, Object> messageNode() {
        Map<String, Object> queryRef = Map.of(
                "sourceType", "ref", "id", "query", "type", "string",
                "value", "${node_start.systemFields.query}");
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_echo");
        n.put("type", "jiuwen.message");
        n.put("configs", Map.of(
                "template", CANARY,
                "userFields", Map.of("inputs", List.of(queryRef), "outputs", List.of()),
                "systemFields", Map.of("inputs", List.of(), "outputs", List.of())));
        n.put("inputs", Map.of("userFields", Map.of("query", "${node_start.systemFields.query}")));
        n.put("outputs", Map.of());
        return n;
    }

    private static Map<String, Object> endNode(String ref) {
        Map<String, Object> field = Map.of(
                "sourceType", "ref", "id", "result", "type", "string", "value", ref);
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_end");
        n.put("type", "jiuwen.end");
        n.put("configs", Map.of(
                "responseMode", "directResponse",
                "responseTemplate", "{{result}}",
                "isStreamOut", false,
                "userFields", Map.of("inputs", List.of(field), "outputs", List.of()),
                "systemFields", Map.of("inputs", List.of(), "outputs", List.of())));
        n.put("inputs", Map.of("userFields", Map.of("result", ref)));
        n.put("outputs", Map.of("responseContent", ""));
        return n;
    }

    private static Map<String, Object> edge(String from, String to) {
        return Map.of(
                "source", Map.of("componentId", from),
                "target", Map.of("componentId", to));
    }
}

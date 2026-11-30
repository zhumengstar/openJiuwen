/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.context.WorkflowStatus;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrAssembleContext;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrAssembleException;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrAssembleResult;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrSource;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * StudioIrSdk 控制器入口测试（FEAT-031 §7）：agent group JSON / bundle 加载（manifest 按
 * agentId 定位主 IR 并注入子 agent），结果元数据暴露与失败包装，直接 Java builder 路径保留。
 *
 * @since 0.1.2
 */
class StudioIrSdkControllerEntryTest {
    @TempDir
    Path bundleDir;

    private static ControllerIrAssembleContext contextWith(Map<String, Map<String, Object>> irByPath) {
        return ControllerIrAssembleContext.builder()
                .irSource(new ControllerIrSource.MapControllerIrSource(irByPath))
                .modelMapping(IrModelMapping.empty())
                .build();
    }

    private static Map<String, Object> rootJson() {
        // 可变异 Map：bundle workflow 用例需要追加 configs.workflows
        // M-6：maxIteration / sysPromptTemplate 为 oracle 必填项（types.py:197-220）
        Map<String, Object> configs = new HashMap<>();
        configs.put("mode", "Controller");
        configs.put("maxIteration", 20);
        configs.put("sysPromptTemplate", "");
        configs.put("agents", List.of(Map.of("id", "child", "ir_path", "ir/child.json")));
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schemaVersion", "0.6.0");
        root.put("agentId", "root");
        root.put("agentVersion", "0.6.0");
        root.put("agentName", "根");
        root.put("description", "d");
        root.put("configs", configs);
        return root;
    }

    private static Map<String, Object> childIr() {
        return Map.of(
                "schemaVersion", "0.6.0",
                "agentId", "child",
                "agentVersion", "0.6.0",
                "agentName", "子",
                "description", "d",
                "configs", Map.of("mode", "Controller", "maxIteration", 20, "sysPromptTemplate", ""));
    }

    private static String toJson(Object o) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(o);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void loadAgentGroupJsonReturnsGroupConfig() {
        AgentGroupConfig group = StudioIrSdk.loadAgentGroupJson(toJson(rootJson()),
                contextWith(Map.of("ir/child.json", childIr())));
        assertThat(group.getGroupId()).isEqualTo("root");
        assertThat(group.getAgents()).extracting(AgentConfig::getId).containsExactly("child", "root");
    }

    @Test
    void loadAgentGroupResultExposesMetadata() {
        ControllerIrAssembleResult result = StudioIrSdk.loadAgentGroupResult(
                rootJson(), contextWith(Map.of("ir/child.json", childIr())));
        assertThat(result.rootAgentId()).isEqualTo("root");
        assertThat(result.agentCount()).isEqualTo(2);
        assertThat(result.referencePaths()).hasSize(2);
        assertThat(result.groupConfig()).isNotNull();
    }

    @Test
    void directJavaBuilderPathStillWorks() {
        // §2.3：直接 Java 配置路径保留，不经 IR 装配
        AgentConfig root = AgentConfig.builder().id("root").build();
        AgentConfig child = AgentConfig.builder().id("child").build();
        AgentGroupConfig group = AgentGroupConfig.builder()
                .groupId("g1").groupName("G1")
                .mainAgent(root).agents(List.of(child))
                .maxAgentCalls(10)
                .build();
        assertThat(group.getMainAgent().getId()).isEqualTo("root");
        assertThat(group.getMaxAgentCalls()).isEqualTo(10);
    }

    // —— bundle 入口 ——

    private void writeBundle(String mainIrJson) throws IOException {
        Files.createDirectories(bundleDir.resolve("ir"));
        Files.writeString(bundleDir.resolve("ir/root.json"), mainIrJson);
        Files.writeString(bundleDir.resolve("ir/child.json"), toJson(childIr()));
        Files.writeString(bundleDir.resolve("manifest.json"),
                "{\"irPathToLocal\":{\"obs/root_1726123456789\":\"ir/root.json\","
                        + "\"obs/child_1726123456789\":\"ir/child.json\"},"
                        + "\"modelMapping\":\"model-mapping.json\"}");
        Files.writeString(bundleDir.resolve("model-mapping.json"),
                "{\"schemaVersion\":\"1\",\"models\":{}}");
    }

    @Test
    void loadAgentGroupFromBundleResolvesMainAndChildren() throws IOException {
        writeBundle(toJson(rootJson()));
        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .build();

        AgentGroupConfig group = StudioIrSdk.loadAgentGroupFromBundle(bundleDir, "root", ctx);

        assertThat(group.getGroupId()).isEqualTo("root");
        assertThat(group.getAgents()).extracting(AgentConfig::getId).containsExactly("child", "root");
        // 根 IR 注入 ir_path（manifest key，按 agentId 定位命中）
        assertThat(group.getMainAgent().getIrPath()).isEqualTo("obs/root_1726123456789");
        // BundleControllerIrSource 自动构造；is_published 按 key 推导
        assertThat(group.getMainAgent().isPublished()).isTrue();
    }

    @Test
    void loadAgentGroupFromBundleResultWithBundleWorkflowMapping() throws IOException {
        // bundle 映射注入：workflow 含 modelName 也能通过挂载校验（§3.3 委托 §4）
        Map<String, Object> root = rootJson();
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) root.get("configs");
        configs.put("workflows", List.of(Map.of("id", "wf-m", "name", "带模型",
                "ir_path", "obs/wf_1726123456789")));
        writeBundle(toJson(root));
        Files.writeString(bundleDir.resolve("ir/wf.json"),
                "{\"workflowId\":\"wf-m\",\"schemaVersion\":\"0.6.0\",\"workflowVersion\":\"0.6.0\","
                        + "\"components\":[{\"id\":\"start\",\"type\":\"jiuwen.start\",\"configs\":{}},"
                        + "{\"id\":\"llm\",\"type\":\"jiuwen.LLMComponent\","
                        + "\"configs\":{\"model\":{\"modelName\":\"glm-4\"}}},"
                        + "{\"id\":\"end\",\"type\":\"jiuwen.end\",\"configs\":{}}],"
                        + "\"connections\":[{\"source\":{\"componentId\":\"start\"},"
                        + "\"target\":{\"componentId\":\"llm\"}},"
                        + "{\"source\":{\"componentId\":\"llm\"},\"target\":{\"componentId\":\"end\"}}]}");
        // 追加 manifest 条目
        Files.writeString(bundleDir.resolve("manifest.json"),
                "{\"irPathToLocal\":{\"obs/root_1726123456789\":\"ir/root.json\","
                        + "\"obs/child_1726123456789\":\"ir/child.json\","
                        + "\"obs/wf_1726123456789\":\"ir/wf.json\"},"
                        + "\"modelMapping\":\"model-mapping.json\"}");
        Files.writeString(bundleDir.resolve("model-mapping.json"),
                "{\"schemaVersion\":\"1\",\"models\":{\"glm-4\":"
                        + "{\"endpoint\":\"https://example.com\",\"apiKey\":\"k\"}}}");
        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .build();

        ControllerIrAssembleResult result = StudioIrSdk.loadAgentGroupFromBundleResult(
                bundleDir, "root", ctx);

        assertThat(result.agentCount()).isEqualTo(2);
        assertThat(result.groupConfig().getMainAgent().getControllerConfig().getWorkflows()).hasSize(1);
    }

    /**
     * issue #440 E17 复刻：bundle 内挂载的 workflow 含 {@code workflowComposite} 子流节点，
     * 子流 IR 位于 bundle 目录且 manifest 已登记 —— SDK 须自动派生 {@code childIrLoader}
     * （随装配结果下传），运行时图装配器（{@link IrWorkflowGraphAssembler}）携带后子流节点
     * 装配期即解析；缺失时装配期只 WARN + skip、调用期抛 {@code IR_SUBWORKFLOW_MISSING}。
     *
     * @throws IOException bundle 目录与 IR 文件写入失败
     */
    @Test
    void bundleChildIrLoaderFeedsRuntimeGraphAssembler() throws IOException {
        Map<String, Object> root = rootJson();
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) root.get("configs");
        configs.put("workflows", List.of(Map.of("id", "wf-sub", "name", "带子流",
                "ir_path", "obs/wf_1726123456789")));
        writeBundle(toJson(root));
        Files.writeString(bundleDir.resolve("ir/wf.json"), toJson(workflowWithSub()));
        Files.writeString(bundleDir.resolve("ir/sub.json"), toJson(minimalWorkflow("sub-wf")));
        Files.writeString(bundleDir.resolve("manifest.json"),
                "{\"irPathToLocal\":{\"obs/root_1726123456789\":\"ir/root.json\","
                        + "\"obs/child_1726123456789\":\"ir/child.json\","
                        + "\"obs/wf_1726123456789\":\"ir/wf.json\","
                        + "\"obs/sub_1726123456789\":\"ir/sub.json\"},"
                        + "\"modelMapping\":\"model-mapping.json\"}");
        Files.writeString(bundleDir.resolve("model-mapping.json"),
                "{\"schemaVersion\":\"1\",\"models\":{}}");
        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .build();

        ControllerIrAssembleResult result = StudioIrSdk.loadAgentGroupFromBundleResult(
                bundleDir, "root", ctx);

        // 1. 装配结果自动派生 childIrLoader（修复点：此前无任何路径派生它）
        assertThat(result.childIrLoader()).isNotNull();
        // 2. manifest 宽松匹配解析子流 IR
        assertThat(result.childIrLoader().apply("obs/sub_1726123456789"))
                .containsKey("components");
        // 3. 未登记路径 → 空 Map（装配期 WARN + skip，不失败父装配）
        assertThat(result.childIrLoader().apply("obs/missing_1726123456789")).isEmpty();
        // 4. 运行时图装配器携带 loader：子流节点装配期解析（loader 调用一次快照 IR）
        AtomicInteger loads = new AtomicInteger();
        Workflow workflow = new IrWorkflowGraphAssembler(
                IrModelMapping.empty(),
                path -> {
                    loads.incrementAndGet();
                    return result.childIrLoader().apply(path);
                })
                .assemble(workflowContext(workflowWithSub()));
        assertThat(workflow).isNotNull();
        assertThat(loads.get()).isEqualTo(1);
    }

    private static Map<String, Object> workflowWithSub() {
        return Map.of(
                "workflowId", "wf-sub",
                "workflowName", "wf-sub",
                "schemaVersion", "0.6.0",
                "workflowVersion", "0.6.0",
                "components", List.of(
                        Map.of("id", "node_start", "type", "jiuwen.start", "configs", Map.of()),
                        Map.of("id", "node_sub", "type", "jiuwen.subWorkflow",
                                "configs", Map.of("reference",
                                        Map.of("path", "obs/sub_1726123456789", "id", "sub-wf"))),
                        Map.of("id", "node_end", "type", "jiuwen.end",
                                "configs", Map.of("responseTemplate", "{{answer}}"))),
                "connections", List.of(
                        Map.of("source", Map.of("componentId", "node_start"),
                                "target", Map.of("componentId", "node_sub")),
                        Map.of("source", Map.of("componentId", "node_sub"),
                                "target", Map.of("componentId", "node_end"))));
    }

    private static Map<String, Object> minimalWorkflow(String id) {
        return Map.of(
                "workflowId", id,
                "workflowName", id,
                "schemaVersion", "0.6.0",
                "workflowVersion", "0.6.0",
                "components", List.of(
                        Map.of("id", "node_start", "type", "jiuwen.start", "configs", Map.of()),
                        Map.of("id", "node_end", "type", "jiuwen.end",
                                "configs", Map.of("responseTemplate", "{{answer}}"))),
                "connections", List.of(Map.of(
                        "source", Map.of("componentId", "node_start"),
                        "target", Map.of("componentId", "node_end"))));
    }

    private static WorkflowContext workflowContext(Map<String, Object> ir) {
        return new WorkflowContext("wf-sub", "wf-sub", "d", WorkflowStatus.RUNNING,
                null, ir, null, ActionAfterCompletionType.CONTINUE, null,
                WorkflowType.GENERAL, "wf-sub", null, null);
    }

    @Test
    void corruptedManifestFailsWithControllerIrInvalid() throws IOException {
        // §2.4 单一异常表面：manifest 损坏不裸透 §4 IrAssembleException，包装为 CONTROLLER_IR_INVALID
        Files.createDirectories(bundleDir.resolve("ir"));
        Files.writeString(bundleDir.resolve("ir/root.json"), toJson(rootJson()));
        Files.writeString(bundleDir.resolve("manifest.json"), "{not json");
        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .irSource(new ControllerIrSource.MapControllerIrSource(Map.of("ir/child.json", childIr())))
                .build();

        assertThatThrownBy(() -> StudioIrSdk.loadAgentGroupFromBundle(
                bundleDir, "root", ctx))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo(
                                    ControllerIrAssembleException.CONTROLLER_IR_INVALID);
                            assertThat(ex.getCause()).isInstanceOf(IrAssembleException.class);
                        })
                .isNotInstanceOf(IrAssembleException.class);
    }

    @Test
    void loadAgentGroupFromBundleByUnknownAgentIdFails() throws IOException {
        // 按 agentId 定位：bundle 中不存在该 agentId → 主 IR 未找到
        writeBundle(toJson(rootJson()));
        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .build();

        assertThatThrownBy(() -> StudioIrSdk.loadAgentGroupFromBundle(bundleDir, "nobody", ctx))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo(
                                    ControllerIrAssembleException.CONTROLLER_IR_INVALID);
                            assertThat(ex.getMessage()).contains("nobody");
                        });
    }

    @Test
    void loadAgentGroupFromBundleByAmbiguousAgentIdFails() throws IOException {
        // 两个 IR 同 agentId → 歧义失败（无法判定主 IR）
        writeBundle(toJson(rootJson()));
        Files.writeString(bundleDir.resolve("ir/child.json"), toJson(rootJson())); // 覆盖 child：与 root 同 agentId
        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .build();

        assertThatThrownBy(() -> StudioIrSdk.loadAgentGroupFromBundle(bundleDir, "root", ctx))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo(
                                    ControllerIrAssembleException.CONTROLLER_IR_INVALID);
                            assertThat(ex.getCause()).isInstanceOf(IrAssembleException.class);
                            assertThat(ex.getCause().getMessage()).contains("歧义");
                        });
    }
}

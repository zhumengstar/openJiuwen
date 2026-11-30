/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.ir.controller.ControllerIrAssembleContext;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrAssembleException;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrAssembleResult;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/**
 * StudioIrSdk 主机 overlay 测试（FEAT-031 §7）：bundle 模型映射为空时，workflow 的 modelName
 * 由 context.modelMapping() 或 hostOverlay 解析；合并链 bundle → context → hostOverlay 逐级按
 * model id 覆盖；全部缺席时挂载即失败。
 *
 * @since 0.1.2
 */
class StudioIrSdkHostOverlayTest {
    @TempDir
    Path bundleDir;

    private void writeBundle(String workflowModelName) throws IOException {
        writeBundle(workflowModelName, "{}");
    }

    private void writeBundle(String workflowModelName, String bundleModelsJson) throws IOException {
        Files.createDirectories(bundleDir.resolve("ir"));
        Files.writeString(bundleDir.resolve("ir/root.json"), rootIrJson());
        Files.writeString(bundleDir.resolve("ir/wf.json"),
                "{\"workflowId\":\"wf-m\",\"schemaVersion\":\"0.6.0\",\"workflowVersion\":\"0.6.0\","
                        + "\"components\":[{\"id\":\"start\",\"type\":\"jiuwen.start\",\"configs\":{}},"
                        + "{\"id\":\"llm\",\"type\":\"jiuwen.LLMComponent\","
                        + "\"configs\":{\"model\":{\"modelName\":\"" + workflowModelName + "\"}}},"
                        + "{\"id\":\"end\",\"type\":\"jiuwen.end\",\"configs\":{}}],"
                        + "\"connections\":[{\"source\":{\"componentId\":\"start\"},"
                        + "\"target\":{\"componentId\":\"llm\"}},"
                        + "{\"source\":{\"componentId\":\"llm\"},\"target\":{\"componentId\":\"end\"}}]}");
        Files.writeString(bundleDir.resolve("manifest.json"),
                "{\"irPathToLocal\":{\"obs/root_1726123456789\":\"ir/root.json\","
                        + "\"obs/wf_1726123456789\":\"ir/wf.json\"},"
                        + "\"modelMapping\":\"model-mapping.json\"}");
        Files.writeString(bundleDir.resolve("model-mapping.json"),
                "{\"schemaVersion\":\"1\",\"models\":" + bundleModelsJson + "}");
    }

    private static String rootIrJson() {
        // 根 IR 必填字段齐全（schemaVersion/agentVersion/agentName/description 非空、mode=Controller、
        // maxIteration / sysPromptTemplate 为 M-6 必填项），与 StudioIrSdkControllerEntryTest.rootJson()
        // 保持一致，否则装配在 schema 校验即失败
        return "{\"schemaVersion\":\"0.6.0\",\"agentId\":\"root\",\"agentVersion\":\"0.6.0\","
                + "\"agentName\":\"root\",\"description\":\"d\","
                + "\"configs\":{\"mode\":\"Controller\",\"maxIteration\":20,\"sysPromptTemplate\":\"\","
                + "\"workflows\":["
                + "{\"id\":\"wf-m\",\"name\":\"带模型\",\"ir_path\":\"obs/wf_1726123456789\"}]}}";
    }

    @Test
    void hostOverlayResolvesWorkflowModelNotInBundleMapping() throws IOException {
        writeBundle("glm-4");
        IrModelMapping overlay = IrModelMapping.filledPlaceholders(Set.of("glm-4"), "http://stub/v1", "k");

        ControllerIrAssembleResult result = StudioIrSdk.loadAgentGroupFromBundleResult(
                bundleDir, "root", ControllerIrAssembleContext.builder().build(), overlay);

        assertThat(result.agentCount()).isEqualTo(1);
        assertThat(result.groupConfig().getMainAgent().getControllerConfig().getWorkflows()).hasSize(1);
    }

    @Test
    void withoutOverlayUnresolvedModelFailsAtMount() throws IOException {
        writeBundle("glm-4");

        assertThatThrownBy(() -> StudioIrSdk.loadAgentGroupFromBundleResult(
                bundleDir, "root", ControllerIrAssembleContext.builder().build(), IrModelMapping.empty()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_WORKFLOW_ASSEMBLE_FAILED));
    }

    @Test
    void contextModelMappingResolvesWorkflowModelNotInBundleMapping() throws IOException {
        // review W2 回归：bundle 映射为空时 context.modelMapping() 不再被丢弃，挂载校验可通过
        writeBundle("glm-4");
        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .modelMapping(IrModelMapping.filledPlaceholders(Set.of("glm-4"), "http://stub/v1", "k"))
                .build();

        ControllerIrAssembleResult result = StudioIrSdk.loadAgentGroupFromBundleResult(
                bundleDir, "root", ctx);

        assertThat(result.agentCount()).isEqualTo(1);
        assertThat(result.groupConfig().getMainAgent().getControllerConfig().getWorkflows()).hasSize(1);
    }

    @Test
    void contextModelMappingOverridesBundleById() throws IOException {
        // 合并链优先级：context 显式映射按 model id 覆盖 bundle 映射（bundle 条目 endpoint 空时须由 context 填实）
        writeBundle("glm-4", "{\"glm-4\":{\"endpoint\":\"\",\"apiKey\":\"\"}}");
        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .modelMapping(IrModelMapping.filledPlaceholders(Set.of("glm-4"), "http://stub/v1", "k"))
                .build();

        ControllerIrAssembleResult result = StudioIrSdk.loadAgentGroupFromBundleResult(
                bundleDir, "root", ctx);

        assertThat(result.groupConfig().getMainAgent().getControllerConfig().getWorkflows()).hasSize(1);
    }

    @Test
    void hostOverlayOverridesContextModelMappingById() throws IOException {
        // 合并链优先级：hostOverlay 最后覆盖 context.modelMapping()（context 条目 endpoint 空时须由 overlay 填实）
        writeBundle("glm-4");
        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .modelMapping(new IrModelMapping(java.util.Map.of(
                        "glm-4", new IrModelMapping.Entry("glm-4", "", "", null))))
                .build();
        IrModelMapping overlay = IrModelMapping.filledPlaceholders(Set.of("glm-4"), "http://stub/v1", "k");

        ControllerIrAssembleResult result = StudioIrSdk.loadAgentGroupFromBundleResult(
                bundleDir, "root", ctx, overlay);

        assertThat(result.groupConfig().getMainAgent().getControllerConfig().getWorkflows()).hasSize(1);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.controllerir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.WorkflowConfig;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrAssembleException;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrAssembleResult;
import com.openjiuwen.studio.dsl.multiagent.HierarchicalAgentGroup;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 离线装配测试（无 LLM、无网络）：bundle → §7 装配 → 组构建的确定性断言。
 * 运行时（真实 LLM 链路）由 scripts/local-e2e.sh 的 real 模式覆盖。
 *
 * @since 0.1.1
 */
class ControllerIrAssemblyTest {
    private static final String MODEL_ID = "1788a9e4-c729-40db-8dd8-7cc20b3e6b7d";
    private static final String ROOT_AGENT_ID = "71abe847-30b8-4bd2-a150-b52c006e93f9";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @AfterEach
    void clearControllerIrOverrides() {
        System.clearProperty("controller.ir.bundle.dir");
        System.clearProperty("controller.ir.root-agent-id");
        System.clearProperty("llm.extra.headers");
    }

    /**
     * 确定性 stub overlay：bundle 模型 id → 桩 endpoint/key（不读环境变量）。
     *
     * @return 桩模型映射 overlay
     */
    private static IrModelMapping stubOverlay() {
        return IrModelMapping.filledPlaceholders(Set.of(MODEL_ID), "http://stub.local/v1", "stub-key");
    }

    @Test
    void assembleFromBundleResolvesMainAndAllWorkflows() {
        ControllerIrAssembleResult result = ControllerIrGroupFactory.assemble(stubOverlay());

        // 根 = 控制器主 Agent；单成员组（无子 Agent）
        assertThat(result.rootAgentId()).isEqualTo(ROOT_AGENT_ID);
        assertThat(result.agentCount()).isEqualTo(1);

        AgentGroupConfig config = result.groupConfig();
        assertThat(config.getGroupId()).isEqualTo(ROOT_AGENT_ID);
        assertThat(config.getMainAgent().getId()).isEqualTo(ROOT_AGENT_ID);
        assertThat(config.getMainAgent().getControllerConfig()).isNotNull();

        // 4 个工作流全部经 ir_path 从 bundle 解析挂载：意图识别（workflow_type
        // IntentIdentification，configName 用 intent_identification id）、2 个 Normal、1 个 Default
        List<String> names = workflowNames(config.getMainAgent().getControllerConfig());
        assertThat(names).containsExactlyInAnyOrder(
                "intentIdentification_1d528d31-dbea-4491-9890-e90c7afb6b94",
                "手机银行-理财-功能完善提示工作流",
                "手机银行-贷款-功能完善提示工作流",
                "手机银行-闲聊工作流");

        // 意图识别 workflow 即主控制器 IR（maincontroller）：workflowId = 62e729c3…
        assertThat(intentWorkflowIr(config.getMainAgent().getControllerConfig()).get("workflowId"))
                .isEqualTo("62e729c3-70b3-42eb-a47b-d35bfa7e75ce");

        // 装配诊断：referencePaths 按装配顺序记录 Agent 引用（根 + 子 Agent；本 bundle 无子 Agent）
        assertThat(result.referencePaths()).hasSize(1);
        assertThat(result.referencePaths().get(0)).contains(ROOT_AGENT_ID);
    }

    @Test
    void workflowIrCarriesInjectedSourceFields() {
        ControllerIrAssembleResult result = ControllerIrGroupFactory.assemble(stubOverlay());
        ControllerConfig cc = result.groupConfig().getMainAgent().getControllerConfig();

        for (WorkflowConfig wf : allWorkflowConfigs(cc)) {
            Map<String, Object> ir = wf.getWorkflowIr();
            assertThat(ir).containsKey("workflowId");
            // oracle async_ir_load 语义：ir_path / is_published 来自加载上下文而非 IR 文件内容
            assertThat(String.valueOf(ir.get("ir_path"))).startsWith("workflow/ir/");
            assertThat(ir.get("is_published")).isEqualTo(Boolean.TRUE);
        }
    }

    @Test
    void assembleFailsWhenModelMappingUnresolved() {
        // 空 overlay（bundle 映射 endpoint/apiKey 为空）→ §7 requireResolved 强校验失败，
        // 经 workflow 挂载包装为 CONTROLLER_WORKFLOW_ASSEMBLE_FAILED
        assertThatThrownBy(() -> ControllerIrGroupFactory.assemble(IrModelMapping.empty()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo("CONTROLLER_WORKFLOW_ASSEMBLE_FAILED");
                            assertThat(ex.getMessage()).contains("workflow IR 装配失败");
                        });
    }

    @Test
    void assembleFailsOnUnresolvableWorkflowReference(@TempDir Path tmpDir) throws IOException {
        // 复制 bundle 到临时目录并把某个 workflow 的 manifest key 改错 →
        // 控制器 IR 的 ir_path 无法解析 → CONTROLLER_IR_REFERENCE_MISSING
        Path bundleDir = BundleResources.bundleDir();
        copyTree(bundleDir, tmpDir);
        Path manifest = tmpDir.resolve("manifest.json");
        Map<String, Object> root = MAPPER.readValue(manifest.toFile(),
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                });
        @SuppressWarnings("unchecked")
        Map<String, Object> pathMap = (Map<String, Object>) root.get("irPathToLocal");
        Map<String, Object> broken = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : pathMap.entrySet()) {
            if (e.getKey().contains("62e729c3")) {
                broken.put(e.getKey().replace("1789891922710", "9999999999999"), e.getValue());
            } else {
                broken.put(e.getKey(), e.getValue());
            }
        }
        root.put("irPathToLocal", broken);
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(manifest.toFile(), root);

        assertThatThrownBy(() -> ControllerIrGroupFactory.assemble(tmpDir, stubOverlay()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code()).isEqualTo("CONTROLLER_IR_REFERENCE_MISSING"));
    }

    @Test
    void groupFactoryWiresRunnableMembers() {
        ControllerIrAssembleResult result = ControllerIrGroupFactory.assemble(stubOverlay());
        // 合并模型映射 = 测试构建的 stub overlay；session 每请求注入（图执行经它创建 workflow session）
        HierarchicalAgentGroup group = ControllerIrGroupFactory.newGroup(
                result, stubOverlay(), new com.openjiuwen.core.session.AgentSession("conv-test", null, null));

        AgentGroupConfig config = group.getGroupConfig();
        assertThat(config.getGroupId()).isEqualTo(ROOT_AGENT_ID);
        assertThat(config.getMainAgent().getFactory()).isNotNull();
        // 工厂产出 ControllerMemberAgent（controller 成员）
        MemberAgent member = config.getMainAgent().getFactory().apply(config.getMainAgent());
        assertThat(member).isNotNull();
        assertThat(group.isRunning()).isFalse();
    }

    @Test
    void materializationRejectsEntriesEscapingBundleRoot(@TempDir Path tmpDir) throws IOException {
        // review S1：manifest 条目驱动的物化目标必须位于物化根内（词法 containment，
        // 与 ControllerIrSource.resolveUnderBundle 同语义；物化目标尚未存在仅做词法校验）
        assertThat(BundleResources.resolveUnderRoot(tmpDir, "ir/child.json"))
                .isEqualTo(tmpDir.resolve("ir/child.json").normalize());
        // 根内 ../ 折叠后仍在根内：放行
        assertThat(BundleResources.resolveUnderRoot(tmpDir, "ir/../model-mapping.json"))
                .isEqualTo(tmpDir.resolve("model-mapping.json").normalize());
        // 逃逸物化根 / 绝对路径：拒绝
        assertThatThrownBy(() -> BundleResources.resolveUnderRoot(tmpDir, "../evil.json"))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> BundleResources.resolveUnderRoot(tmpDir, "ir/../../evil.json"))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> BundleResources.resolveUnderRoot(tmpDir, "/etc/passwd"))
                .isInstanceOf(IOException.class);
    }

    @Test
    void bundleDirectoryOverrideUsesSystemProperty(@TempDir Path tmpDir) throws IOException {
        copyTree(BundleResources.bundleDir(), tmpDir);
        System.setProperty("controller.ir.bundle.dir", tmpDir.toString());

        assertThat(BundleResources.bundleDir()).isEqualTo(tmpDir.toAbsolutePath().normalize());
    }

    @Test
    void rootAgentIdOverrideUsesSystemProperty() {
        System.setProperty("controller.ir.root-agent-id", "sit-root-agent");

        assertThat(ControllerIrGroupFactory.rootAgentId()).isEqualTo("sit-root-agent");
    }

    @Test
    void extraHeadersUseSystemPropertyJson() {
        System.setProperty("llm.extra.headers", "{\"X-SIT-Canary\":\"e09\"}");

        assertThat(LlmSupport.extraHeaders()).containsEntry("X-SIT-Canary", "e09");
    }

    // —— helpers ——

    private static List<String> workflowNames(ControllerConfig cc) {
        return allWorkflowConfigs(cc).stream()
                .map(WorkflowConfig::getConfigName)
                .collect(Collectors.toList());
    }

    /**
     * general + intent + default（workflow_type: Normal / IntentIdentification / Default 分类挂载）。
     *
     * @param cc 主控制器配置
     * @return 全部工作流配置（general + intent + default 顺序）
     */
    private static List<WorkflowConfig> allWorkflowConfigs(ControllerConfig cc) {
        List<WorkflowConfig> out = new ArrayList<>();
        for (Object o : cc.getWorkflows()) {
            if (!(o instanceof WorkflowConfig wf)) {
                throw new AssertionError("非 WorkflowConfig: " + o);
            }
            out.add(wf);
        }
        for (Object o : cc.getIntentWorkflows()) {
            if (!(o instanceof WorkflowConfig wf)) {
                throw new AssertionError("非 WorkflowConfig: " + o);
            }
            out.add(wf);
        }
        if (cc.getDefaultWorkflow() instanceof WorkflowConfig def) {
            out.add(def);
        }
        return out;
    }

    private static Map<String, Object> intentWorkflowIr(ControllerConfig cc) {
        for (Object o : cc.getIntentWorkflows()) {
            if (o instanceof WorkflowConfig wf) {
                return wf.getWorkflowIr();
            }
        }
        throw new AssertionError("缺少 intent workflow");
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (var stream = Files.walk(from)) {
            for (Path source : stream.filter(Files::isRegularFile).toList()) {
                Path target = to.resolve(from.relativize(source).toString());
                Files.createDirectories(target.getParent());
                Files.copy(source, target);
            }
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.ir.controller.ControllerIrSchemaValidator.ControllerIrPath;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * ControllerIrSchemaValidator 测试（FEAT-031 §7）：Agent IR 必填字段/类型/版本/mode 校验，
 * 以及子引用与 workflow 挂载校验的错误码映射。
 *
 * @since 0.1.2
 */
class ControllerIrSchemaValidatorTest {
    private static ControllerIrSchemaValidator validator() {
        return new ControllerIrSchemaValidator();
    }

    private static ControllerIrPath path() {
        return new ControllerIrPath("root", "ir/root.json");
    }

    private static Map<String, Object> validIr() {
        return Map.of(
                "schemaVersion", "0.6.0",
                "agentId", "root",
                "agentVersion", "0.6.0",
                "agentName", "根",
                "description", "d",
                "configs", Map.of("mode", "Controller"));
    }

    @Test
    void acceptsValidAgentIr() {
        assertThatCode(() -> validator().validateAgentIr(validIr(), path())).doesNotThrowAnyException();
    }

    @Test
    void rejectsMissingRequiredFields() {
        for (String missing : List.of("schemaVersion", "agentId", "agentVersion", "agentName",
                "description", "configs")) {
            Map<String, Object> ir = new java.util.HashMap<>(validIr());
            ir.remove(missing);
            assertThatThrownBy(() -> validator().validateAgentIr(ir, path()))
                    .as("missing " + missing)
                    .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                            ex -> assertThat(ex.code())
                                    .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));
        }
    }

    @Test
    void rejectsNonStringAgentId() {
        // §2.4 错误码映射：agentId 非字符串 → SCHEMA_INVALID（装配器不再抛原始 ClassCastException）
        Map<String, Object> ir = new java.util.HashMap<>(validIr());
        ir.put("agentId", 42);
        assertThatThrownBy(() -> validator().validateAgentIr(ir, path()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));
    }

    @Test
    void rejectsBlankAgentId() {
        // §2.4：agentId 空白 → CONTROLLER_AGENT_ID_INVALID
        Map<String, Object> ir = new java.util.HashMap<>(validIr());
        ir.put("agentId", "");
        assertThatThrownBy(() -> validator().validateAgentIr(ir, path()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_AGENT_ID_INVALID));
    }

    @Test
    void blankDescriptionIsAccepted() {
        // M-6：oracle types.py:177-183 对 schemaVersion / agentName / description 只要求存在且为 str，
        // 空串合法（Pydantic Field(...) 不做非空校验）——Java 侧不再按 isBlank 拒绝
        for (String field : List.of("schemaVersion", "agentName", "description")) {
            Map<String, Object> ir = new java.util.HashMap<>(validIr());
            ir.put(field, "");
            assertThatCode(() -> validator().validateAgentIr(ir, path()))
                    .as("blank " + field)
                    .doesNotThrowAnyException();
        }
    }

    @Test
    void rejectsNonStringAgentName() {
        // agentName 非字符串 → SCHEMA_INVALID（不再穿透到 AgentGroupConfig.builder）
        Map<String, Object> ir = new java.util.HashMap<>(validIr());
        ir.put("agentName", 42);
        assertThatThrownBy(() -> validator().validateAgentIr(ir, path()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));
    }

    @Test
    void rejectsUnsupportedVersion() {
        Map<String, Object> ir = new java.util.HashMap<>(validIr());
        ir.put("agentVersion", "0.7.0");
        assertThatThrownBy(() -> validator().validateAgentIr(ir, path()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo(
                                    ControllerIrAssembleException.CONTROLLER_IR_VERSION_NOT_SUPPORTED);
                            assertThat(ex.getMessage()).contains("0.7.0").contains("0.6.0");
                        });
    }

    @Test
    void rejectsMissingOrUnknownMode() {
        Map<String, Object> noMode = new java.util.HashMap<>(validIr());
        noMode.put("configs", Map.of());
        assertThatThrownBy(() -> validator().validateAgentIr(noMode, path()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));

        Map<String, Object> unknownMode = new java.util.HashMap<>(validIr());
        unknownMode.put("configs", Map.of("mode", "RAG"));
        assertThatThrownBy(() -> validator().validateAgentIr(unknownMode, path()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo(
                                    ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID);
                            assertThat(ex).hasMessageContaining("运行期仅支持");
                        });
    }

    @Test
    void rejectsPlanExecuteModeWithRuntimeSupportHint() {
        // M-5：oracle 装配期值域为 6 种（types.py typeList），Java 运行期仅实现 ReAct / Controller，
        // 装配期 fail-fast 并在文案中列出支持值 + README 有意差异指引
        Map<String, Object> ir = new java.util.HashMap<>(validIr());
        ir.put("configs", Map.of("mode", "PlanExecute"));
        assertThatThrownBy(() -> validator().validateAgentIr(ir, path()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo(
                                    ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID);
                            assertThat(ex).hasMessageContaining("运行期仅支持")
                                    .hasMessageContaining("README");
                        });
    }

    @Test
    void schemaLevelAcceptsReActMode() {
        // schema 层允许 ReAct；Controller-only 强校验在装配层（Task 13）
        Map<String, Object> ir = new java.util.HashMap<>(validIr());
        ir.put("configs", Map.of("mode", "ReAct"));
        assertThatCode(() -> validator().validateAgentIr(ir, path())).doesNotThrowAnyException();
    }

    @Test
    void rejectsNonArrayAgentsOrWorkflows() {
        Map<String, Object> badAgents = new java.util.HashMap<>(validIr());
        badAgents.put("configs", Map.of("mode", "Controller", "agents", "not-array"));
        assertThatThrownBy(() -> validator().validateAgentIr(badAgents, path()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));

        Map<String, Object> badWorkflows = new java.util.HashMap<>(validIr());
        badWorkflows.put("configs", Map.of("mode", "Controller", "workflows", 42));
        assertThatThrownBy(() -> validator().validateAgentIr(badWorkflows, path()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));
    }

    // —— validateChildReference ——

    @Test
    void childReferenceAcceptsValid() {
        assertThatCode(() -> validator().validateChildReference(
                Map.of("id", "c1", "ir_path", "workflow/ir/c1_1726123456789"), path()))
                .doesNotThrowAnyException();
    }

    @Test
    void childReferenceRequiresIdAndIrPath() {
        assertThatThrownBy(() -> validator().validateChildReference(
                Map.of("ir_path", "workflow/ir/c1"), path()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));
        assertThatThrownBy(() -> validator().validateChildReference(
                Map.of("id", "c1"), path()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));
    }

    @Test
    void childReferenceRejectsNonControllerMode() {
        assertThatThrownBy(() -> validator().validateChildReference(
                Map.of("id", "c1", "ir_path", "ir/c1.json", "mode", "ReAct"), path()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_MODE_INVALID));
    }

    // —— validateWorkflowMount ——

    @Test
    void workflowMountAcceptsValid() {
        assertThatCode(() -> validator().validateWorkflowMount(
                Map.of("ir_path", "workflow/ir/w1_1726123456789",
                        "workflow_type", "Start", "action_after_completion", "Continue"), path()))
                .doesNotThrowAnyException();
    }

    @Test
    void workflowMountRequiresIrPath() {
        assertThatThrownBy(() -> validator().validateWorkflowMount(
                Map.of("workflow_type", "Start"), path()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));
    }

    @Test
    void workflowMountRejectsNonStringWorkflowType() {
        assertThatThrownBy(() -> validator().validateWorkflowMount(
                Map.of("ir_path", "ir/w1.json", "workflow_type", 42), path()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));
    }

    @Test
    void workflowMountRejectsInvalidAction() {
        assertThatThrownBy(() -> validator().validateWorkflowMount(
                Map.of("ir_path", "ir/w1.json", "action_after_completion", "Banana"), path()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_WORKFLOW_ACTION_INVALID));
    }
}

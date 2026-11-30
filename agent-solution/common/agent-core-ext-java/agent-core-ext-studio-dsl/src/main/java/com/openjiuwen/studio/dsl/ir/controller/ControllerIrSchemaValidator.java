/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 控制器 IR schema 校验器（§7 §4.2）：校验根 / 子 Agent IR 与 Workflow 挂载声明。
 * 顶层必填集与 mode 值域对齐 oracle AgentIrValidator；版本命中
 * {@link ControllerIrVersionSupport#SUPPORTED}。
 * Controller-only 强校验（mode != Controller 失败）在装配层（ControllerGroupAssembler）执行。
 *
 * @since 0.1.2
 */
public final class ControllerIrSchemaValidator {
    private static final Set<String> SCHEMA_LEVEL_MODES = Set.of("ReAct", "Controller");

    /**
     * 校验根 / 子 Agent IR：顶层必填集、agentId / 字符串字段、agentVersion 支持清单、
     * configs.mode 值域与 agents / workflows 容器类型（§7 §4.2）。
     * 字符串字段只要求存在且为 str（空串合法，oracle types.py:177-183）；agentId 仍要求非空。
     * 校验失败抛 {@link ControllerIrAssembleException}（schema / agentId / 版本类错误码）。
     *
     * @param ir Agent IR Map
     * @param path 诊断路径（agentPath + irPath）
     */
    public void validateAgentIr(Map<String, Object> ir, ControllerIrPath path) {
        for (String required : List.of("schemaVersion", "agentId", "agentVersion", "agentName",
                "description", "configs")) {
            if (!ir.containsKey(required)) {
                throw fail("缺少必填字段: " + required, path);
            }
        }
        // §2.4：agentId 缺失/空白 → CONTROLLER_AGENT_ID_INVALID；非字符串 → SCHEMA_INVALID
        Object agentIdObj = ir.get("agentId");
        if (!(agentIdObj instanceof String agentIdStr) || agentIdStr.isBlank()) {
            if (agentIdObj == null || (agentIdObj instanceof String s && s.isBlank())) {
                throw ControllerIrAssembleException.of(
                        ControllerIrAssembleException.CONTROLLER_AGENT_ID_INVALID,
                        "agentId 缺失或空白 @ " + path);
            }
            throw fail("agentId 必须为字符串", path);
        }
        // oracle types.py:177-183：schemaVersion / agentName / description 只要求存在且为 str，
        // 空串合法（Pydantic Field(...) 不做非空校验）；缺失由上方必填集拦截
        for (String field : List.of("schemaVersion", "agentName", "description")) {
            Object v = ir.get(field);
            if (!(v instanceof String)) {
                throw fail(field + " 必须为字符串", path);
            }
        }
        Object agentVersion = ir.get("agentVersion");
        if (!(agentVersion instanceof String version) || !ControllerIrVersionSupport.supports(version)) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_IR_VERSION_NOT_SUPPORTED,
                    "不支持的 agentVersion: " + agentVersion + "，支持清单: "
                            + ControllerIrVersionSupport.SUPPORTED);
        }
        Object configsObj = ir.get("configs");
        if (!(configsObj instanceof Map<?, ?> configs)) {
            throw fail("configs 必须是对象", path);
        }
        Object mode = configs.get("mode");
        if (!(mode instanceof String modeStr) || !SCHEMA_LEVEL_MODES.contains(modeStr)) {
            throw fail("configs.mode 必须显式为 ReAct / Controller(Java 运行期仅支持这两种;"
                    + "oracle 另允许 RAG/ToolUse/PlanExecute 装配,属有意差异见 README),实际: "
                    + mode, path);
        }
        Object agents = configs.get("agents");
        if (agents != null && !(agents instanceof List<?>)) {
            throw fail("configs.agents 必须是数组", path);
        }
        Object workflows = configs.get("workflows");
        if (workflows != null && !(workflows instanceof List<?>)) {
            throw fail("configs.workflows 必须是数组", path);
        }
    }

    /**
     * configs.agents[*] 元素校验（§3.2 / §3.4）：id / ir_path 必填；mode 若存在必须为 Controller。
     *
     * @param child 子 Agent 引用声明
     * @param parentPath 父 Agent 诊断路径
     */
    public void validateChildReference(Map<String, Object> child, ControllerIrPath parentPath) {
        Object id = child.get("id");
        if (!(id instanceof String idStr) || idStr.isBlank()) {
            throw fail("configs.agents[].id 必须为非空字符串", parentPath);
        }
        Object irPath = child.get("ir_path");
        if (!(irPath instanceof String irPathStr) || irPathStr.isBlank()) {
            throw fail("configs.agents[].ir_path 必须为非空字符串", parentPath);
        }
        Object mode = child.get("mode");
        if (mode != null && !"Controller".equals(mode)) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_IR_MODE_INVALID,
                    "子 Agent 引用 mode 必须为 Controller，实际: " + mode + " @ " + parentPath);
        }
    }

    /**
     * configs.workflows[*] 挂载声明校验（§3.3 / §4.2）。
     *
     * @param mount 工作流挂载声明
     * @param parentPath 父 Agent 诊断路径
     */
    public void validateWorkflowMount(Map<String, Object> mount, ControllerIrPath parentPath) {
        Object irPath = mount.get("ir_path");
        if (!(irPath instanceof String irPathStr) || irPathStr.isBlank()) {
            throw fail("configs.workflows[].ir_path 必须为非空字符串", parentPath);
        }
        Object workflowType = mount.get("workflow_type");
        if (workflowType != null && !(workflowType instanceof String)) {
            throw fail("configs.workflows[].workflow_type 必须是字符串", parentPath);
        }
        Object action = mount.get("action_after_completion");
        if (action != null) {
            if (!(action instanceof String actionStr)
                    || ActionAfterCompletionType.fromString(actionStr).isEmpty()) {
                throw ControllerIrAssembleException.of(
                        ControllerIrAssembleException.CONTROLLER_WORKFLOW_ACTION_INVALID,
                        "configs.workflows[].action_after_completion 非法: " + action + " @ " + parentPath);
            }
        }
    }

    /**
     * 定位字段由调用方补 locate；此处返回带 path 的 schema 失败。
     *
     * @param message 失败原因
     * @param path 诊断路径
     * @return 带 path 的 schema 失败异常
     */
    private static ControllerIrAssembleException fail(String message, ControllerIrPath path) {
        return ControllerIrAssembleException.of(
                ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID,
                message + " @ " + path);
    }

    /** 诊断路径（§4.2）：agentPath 形如 root-&gt;child；irPath 为引用路径。 */
    public static final class ControllerIrPath {
        private final String agentPath;
        private final String irPath;

        public ControllerIrPath(String agentPath, String irPath) {
            this.agentPath = agentPath;
            this.irPath = irPath;
        }

        public String agentPath() {
            return agentPath;
        }

        public String irPath() {
            return irPath;
        }

        @Override
        public String toString() {
            return agentPath + "(" + irPath + ")";
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

/**
 * 控制器 IR 装配失败异常。错误码见 {@link #CONTROLLER_IR_INVALID} 等常量；
 * agentId / agentPath / irPath / referencePath 为可诊断定位字段；
 * 敏感信息（endpoint 密钥、token、header 值）不得进入 message（§7 §2.4）。
 *
 * @since 0.1.2
 */
public final class ControllerIrAssembleException extends RuntimeException {
    /** 通用 IR 非法：输入不可解析、内容为空，或 bundle 模型映射 / 主 IR 不可读。 */
    public static final String CONTROLLER_IR_INVALID = "CONTROLLER_IR_INVALID";

    /** agentVersion 不在支持清单（见 {@link ControllerIrVersionSupport#SUPPORTED}）。 */
    public static final String CONTROLLER_IR_VERSION_NOT_SUPPORTED = "CONTROLLER_IR_VERSION_NOT_SUPPORTED";

    /** Agent IR schema 非法：必填字段、字段类型或容器形态不符。 */
    public static final String CONTROLLER_IR_SCHEMA_INVALID = "CONTROLLER_IR_SCHEMA_INVALID";

    /** mode 非法：configs.mode 或子 Agent 引用 mode 不是 Controller。 */
    public static final String CONTROLLER_IR_MODE_INVALID = "CONTROLLER_IR_MODE_INVALID";

    /** 子 IR 引用缺失或路径逃逸（含未提供 irSource 的 Workflow 引用）。 */
    public static final String CONTROLLER_IR_REFERENCE_MISSING = "CONTROLLER_IR_REFERENCE_MISSING";

    /** 引用成环：agentId 或 ir_path 在引用链上重复出现。 */
    public static final String CONTROLLER_IR_CYCLE = "CONTROLLER_IR_CYCLE";

    /** 引用递归深度超过 maxDepth 上限。 */
    public static final String CONTROLLER_IR_DEPTH_EXCEEDED = "CONTROLLER_IR_DEPTH_EXCEEDED";

    /** agentId 缺失、空白或重复。 */
    public static final String CONTROLLER_AGENT_ID_INVALID = "CONTROLLER_AGENT_ID_INVALID";

    /** 模型映射缺失：modelConfig 非对象或缺非空 modelName。 */
    public static final String CONTROLLER_MODEL_MAPPING_MISSING = "CONTROLLER_MODEL_MAPPING_MISSING";

    /** Workflow 挂载装配失败。 */
    public static final String CONTROLLER_WORKFLOW_ASSEMBLE_FAILED = "CONTROLLER_WORKFLOW_ASSEMBLE_FAILED";

    /** action_after_completion 取值非法。 */
    public static final String CONTROLLER_WORKFLOW_ACTION_INVALID = "CONTROLLER_WORKFLOW_ACTION_INVALID";

    /** 组配置非法：max_agent_calls 非整数或小于 1。 */
    public static final String CONTROLLER_GROUP_CONFIG_INVALID = "CONTROLLER_GROUP_CONFIG_INVALID";

    /** 插件装配失败。 */
    public static final String CONTROLLER_PLUGIN_ASSEMBLE_FAILED = "CONTROLLER_PLUGIN_ASSEMBLE_FAILED";

    /** MCP 装配失败。 */
    public static final String CONTROLLER_MCP_ASSEMBLE_FAILED = "CONTROLLER_MCP_ASSEMBLE_FAILED";

    private final String code;
    private final String agentId;
    private final String agentPath;
    private final String irPath;
    private final String referencePath;

    private ControllerIrAssembleException(String code, String message, Throwable cause,
                                          String agentId, String agentPath, String irPath, String referencePath) {
        super(message, cause);
        this.code = code;
        this.agentId = agentId;
        this.agentPath = agentPath;
        this.irPath = irPath;
        this.referencePath = referencePath;
    }

    /**
     * 构造不带 cause 的装配异常；定位字段留空。
     *
     * @param code 错误码（见本类常量）
     * @param message 失败原因（不得含敏感信息）
     * @return 装配异常实例
     */
    public static ControllerIrAssembleException of(String code, String message) {
        return new ControllerIrAssembleException(code, message, null, null, null, null, null);
    }

    /**
     * 构造带 cause 的装配异常；定位字段留空。
     *
     * @param code 错误码（见本类常量）
     * @param message 失败原因（不得含敏感信息）
     * @param cause 原始异常
     * @return 装配异常实例
     */
    public static ControllerIrAssembleException of(String code, String message, Throwable cause) {
        return new ControllerIrAssembleException(code, message, cause, null, null, null, null);
    }

    /**
     * 返回带定位字段的新实例；原实例不变。
     *
     * @param agentId 诊断用 agentId
     * @param agentPath 诊断用 agent 路径
     * @param irPath 诊断用引用路径
     * @param referencePath 诊断用引用链
     * @return 带定位字段的新异常实例
     */
    public ControllerIrAssembleException locate(String agentId, String agentPath,
                                                String irPath, String referencePath) {
        return new ControllerIrAssembleException(code, getMessage(), getCause(),
                agentId, agentPath, irPath, referencePath);
    }

    public String code() {
        return code;
    }

    public String agentId() {
        return agentId;
    }

    public String agentPath() {
        return agentPath;
    }

    public String irPath() {
        return irPath;
    }

    public String referencePath() {
        return referencePath;
    }
}

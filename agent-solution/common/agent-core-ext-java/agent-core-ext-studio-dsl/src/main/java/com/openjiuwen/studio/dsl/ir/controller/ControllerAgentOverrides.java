/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

/**
 * 父级声明的子 Agent 覆盖（§4.5）：承载 description、intent 与 mode；空字符串视为未声明。
 * mode 覆盖仅写入子 {@code AgentMetadata.mode}（oracle {@code ir_converter.py} 语义）；
 * 子 IR 自身的 {@code ControllerConfig.planMode} 不受影响（oracle {@code get_task_model}
 * 恒以子 IR {@code configs.mode} 构建计划配置）。
 *
 * @since 0.1.2
 */
public final class ControllerAgentOverrides {
    private final String description;
    private final String intentName;
    private final String intentDescription;
    private final String mode;

    private ControllerAgentOverrides(String description, String intentName, String intentDescription, String mode) {
        this.description = description;
        this.intentName = intentName;
        this.intentDescription = intentDescription;
        this.mode = mode;
    }

    /**
     * 未声明覆盖的空实例：description / intent / mode 均为 null。
     *
     * @return 未声明覆盖实例
     */
    public static ControllerAgentOverrides none() {
        return new ControllerAgentOverrides(null, null, null, null);
    }

    /**
     * 构造显式覆盖实例；空字符串由使用方按未声明语义处理。
     *
     * @param description 覆盖的 description
     * @param intentName 覆盖的 intent 名称
     * @param intentDescription 覆盖的 intent 描述
     * @param mode 覆盖的 mode（子引用声明时已由 schema 校验为 Controller）
     * @return 覆盖实例
     */
    public static ControllerAgentOverrides of(String description, String intentName, String intentDescription,
                                              String mode) {
        return new ControllerAgentOverrides(description, intentName, intentDescription, mode);
    }

    public String description() {
        return description;
    }

    public String intentName() {
        return intentName;
    }

    public String intentDescription() {
        return intentDescription;
    }

    public String mode() {
        return mode;
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * ControllerIrAssembleException 测试（FEAT-031 §7）：错误码与消息、{@code locate} 诊断字段填充、
 * cause 保留。
 *
 * @since 0.1.2
 */
class ControllerIrAssembleExceptionTest {
    @Test
    void carriesCodeAndMessage() {
        ControllerIrAssembleException ex = ControllerIrAssembleException.of(
                ControllerIrAssembleException.CONTROLLER_IR_CYCLE, "cycle detected");
        assertThat(ex.code()).isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_CYCLE);
        assertThat(ex.getMessage()).isEqualTo("cycle detected");
        assertThat(ex.agentId()).isNull();
        assertThat(ex.referencePath()).isNull();
    }

    @Test
    void locateAttachesDiagnosticFields() {
        ControllerIrAssembleException ex = ControllerIrAssembleException
                .of(ControllerIrAssembleException.CONTROLLER_IR_CYCLE, "cycle")
                .locate("root", "root->child", "ir/child.json", "root->child");
        assertThat(ex.code()).isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_CYCLE);
        assertThat(ex.agentId()).isEqualTo("root");
        assertThat(ex.agentPath()).isEqualTo("root->child");
        assertThat(ex.irPath()).isEqualTo("ir/child.json");
        assertThat(ex.referencePath()).isEqualTo("root->child");
    }

    @Test
    void preservesCause() {
        IllegalStateException cause = new IllegalStateException("boom");
        ControllerIrAssembleException ex = ControllerIrAssembleException.of(
                ControllerIrAssembleException.CONTROLLER_PLUGIN_ASSEMBLE_FAILED, "plugin failed", cause);
        assertThat(ex.getCause()).isSameAs(cause);
    }
}

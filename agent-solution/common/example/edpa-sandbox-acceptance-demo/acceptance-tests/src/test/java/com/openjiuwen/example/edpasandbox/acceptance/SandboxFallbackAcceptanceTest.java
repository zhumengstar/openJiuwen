/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.edpasandbox.acceptance;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.example.edpasandbox.support.DriveResult;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * FEAT-049 降级收口（F 族）+ 基线（G 族）黑盒验收。
 *
 * <p>断言口径（对齐 testplan §5.1）：工具结果文案的「sandbox unavailable:」/「sandbox exitCode=」
 * 前缀是 EDPA rail 层对外拒绝文案，结构化日志 marker 是需求契约认可的事件可观测面。</p>
 *
 * @since 0.1.2
 */
@Tag("feat-049")
class SandboxFallbackAcceptanceTest extends SandboxAcceptanceBase {
    @Test
    @DisplayName("G1 沙箱正常路径：技能脚本在沙箱执行成功，无降级事件")
    void g1NormalSandboxExecution() {
        DriveResult result = a2a.send(newContext(), null, "请调用沙箱脚本执行 echo sandbox-ok");

        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(result.state()).isIn(DriveResult.TaskState.COMPLETED, DriveResult.TaskState.INPUT_REQUIRED);
        assertThat(fakeJiuwenBox.execCount()).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("F1 默认 fail：沙箱不可达时拒绝，工具结果含 sandbox unavailable 前缀")
    void f1FailRejectWhenSandboxUnavailable() {
        // 沙箱服务不可达（FakeJiuwenBox 未启动或服务 URL 指向死端口）
        restartWithMode("fail");
        sutStack.stop();
        try {
            // 无沙箱后端：exec 连接失败 → fail 策略 → rail 拒绝
            DriveResult result = a2a.send(newContext(), null, "请调用沙箱脚本执行 echo hello");

            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(result.allText()).contains("sandbox unavailable");
        } finally {
            startStack();
        }
    }

    @Test
    @DisplayName("F2 显式 local-execute：沙箱不可达时本地降级执行成功")
    void f2LocalExecuteFallback() {
        restartWithMode("local-execute");
        sutStack.stop();
        try {
            DriveResult result = a2a.send(newContext(), null, "请调用沙箱脚本执行 echo hello");

            assertThat(result.statusCode()).isEqualTo(200);
            // 本地降级：结果不应再是「sandbox unavailable」拒绝
            assertThat(result.allText()).doesNotContain("sandbox unavailable");
        } finally {
            startStack();
        }
    }

    @Test
    @DisplayName("F3 脚本执行失败（exitCode≠0）+ fail：工具结果含 sandbox exitCode 前缀")
    void f3FailOnScriptNonZeroExit() {
        restartWithMode("fail");
        fakeJiuwenBox.failNextExec();
        try {
            DriveResult result = a2a.send(newContext(), null, "请调用沙箱脚本执行一个会失败的命令");

            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(result.allText()).contains("sandbox exitCode");
        } finally {
            startStack();
        }
    }

    @Test
    @DisplayName("F3 有状态降级：连续失败后仍可恢复（重连后正常执行）")
    void f3RecoverAfterFailure() {
        restartWithMode("fail");
        String context = newContext();
        // 第一次注入脚本失败
        fakeJiuwenBox.failNextExec();
        DriveResult first = a2a.send(context, null, "请调用沙箱脚本执行一个会失败的命令");
        assertThat(first.allText()).contains("sandbox exitCode");

        // 第二次正常：沙箱仍可用，正常执行
        DriveResult second = a2a.send(context, first.taskId(), "请再次调用沙箱脚本执行 echo sandbox-ok");
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(fakeJiuwenBox.execCount()).isGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("F1 降级拒绝事件 marker 可检索")
    void f1DeniedMarkerEmitted() {
        restartWithMode("fail");
        sutStack.stop();
        try {
            a2a.send(newContext(), null, "请调用沙箱脚本执行 echo hello");
            List<String> markers = List.of("[EDP-SANDBOX-FALLBACK-DENIED]", "[EDP-SANDBOX-FALLBACK]");
            assertThat(logProbe.waitForAny(markers)).isTrue();
        } finally {
            startStack();
        }
    }
}
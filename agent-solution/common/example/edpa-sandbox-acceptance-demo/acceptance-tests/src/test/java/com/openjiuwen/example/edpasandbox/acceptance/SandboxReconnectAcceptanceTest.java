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
 * FEAT-049 自动重连（R 族）黑盒验收。
 *
 * <p>R2 覆盖「沙箱服务重启 → 实例全丢 → 首次调用触发重建」闭环；R1 幂等以 FakeJiuwenBox 的
 * upload 计数（deployTo）在黑盒层验证事件去重，部署动作幂等内部机制仍归白盒 U4。</p>
 *
 * @since 0.1.2
 */
@Tag("feat-049")
class SandboxReconnectAcceptanceTest extends SandboxAcceptanceBase {
    @Test
    @DisplayName("R2 沙箱服务重启：实例全丢后首次调用触发重建并正常执行")
    void r2ReconnectAfterServiceRestart() {
        restartWithMode("fail");
        String context = newContext();

        // 首轮正常执行，确认实例已建立
        DriveResult before = a2a.send(context, null, "请调用沙箱脚本执行 echo sandbox-ok");
        assertThat(before.statusCode()).isEqualTo(200);

        // 模拟 jiuwenbox 服务重启：清空全部实例
        int uploadsBefore = fakeJiuwenBox.uploadCount();
        fakeJiuwenBox.restart();

        // 实例全丢后首次调用：触发重建 + 重部署
        DriveResult after = a2a.send(context, before.taskId(), "请再次调用沙箱脚本执行 echo sandbox-ok");
        assertThat(after.statusCode()).isEqualTo(200);
        assertThat(fakeJiuwenBox.execCount()).isGreaterThanOrEqualTo(2);
        // 重建后应发生重部署（upload 计数增加）
        assertThat(fakeJiuwenBox.uploadCount()).isGreaterThanOrEqualTo(uploadsBefore + 1);

        // 重建后重部署事件 marker 可检索
        assertThat(logProbe.waitForAny(List.of("[EDP-SANDBOX-REDEPLOY]"))).isTrue();
    }

    @Test
    @DisplayName("R2 实例丢失后恢复可用（无降级拒绝）")
    void r2RecoveredWithoutDenied() {
        restartWithMode("fail");
        String context = newContext();
        DriveResult first = a2a.send(context, null, "请调用沙箱脚本执行 echo sandbox-ok");
        assertThat(first.statusCode()).isEqualTo(200);

        fakeJiuwenBox.restart();
        DriveResult second = a2a.send(context, first.taskId(), "请再次调用沙箱脚本执行 echo sandbox-ok");

        // 重建成功后应正常执行，而非降级拒绝
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.allText()).doesNotContain("sandbox unavailable");
    }
}
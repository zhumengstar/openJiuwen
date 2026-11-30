/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.user;

import com.openjiuwen.lead.admin.knowledge.RagConnectionEntity;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * UserKbController 默认接入配置选取单测 — 锁优先级语义：
 * admin 配置（userKbDefaultConnectionId，2026-10 公司库·会话级隔离）> fastgpt（既有行为不变）
 * > mineru（2026-10 投价管线接入）> null。仅认 active；配置的连接失效（删/停用）自动回落内置优先级。
 */
class UserKbControllerTest {
    private RagConnectionEntity conn(String id, String provider, String status) {
        RagConnectionEntity c = new RagConnectionEntity();
        c.setId(id);
        c.setProvider(provider);
        c.setStatus(status);
        return c;
    }

    // ── 配置优先级（B2：userKbDefaultConnectionId） ──

    @Test
    void configuredConnectionTakesPriority_overFastgpt() {
        // admin 把默认接入配成 mineru（投价管线）→ 即使有 fastgpt 也不用
        assertEquals("rc-m", UserKbController.pickDefaultConnection(
                List.of(conn("rc-m", "mineru", "active"), conn("rc-f", "fastgpt", "active")),
                "rc-m").getId());
    }

    @Test
    void notConfigured_fallsBackToBuiltinPriorityFastgptFirst() {
        assertEquals("rc-f", UserKbController.pickDefaultConnection(
                List.of(conn("rc-m", "mineru", "active"), conn("rc-f", "fastgpt", "active")),
                null).getId());
        assertEquals("rc-f", UserKbController.pickDefaultConnection(
                List.of(conn("rc-m", "mineru", "active"), conn("rc-f", "fastgpt", "active")),
                "  ").getId(), "空白=未配置");
    }

    @Test
    void configuredInvalid_silentlyFallsBackToBuiltinPriority() {
        // 配置的连接被删（不在列表）或停用（非 active）→ 不报错，回落 fastgpt→mineru
        assertEquals("rc-f", UserKbController.pickDefaultConnection(
                List.of(conn("rc-f", "fastgpt", "active"), conn("rc-m", "mineru", "active")),
                "rc-gone").getId(), "配置的连接已被删除 → 回落");
        assertEquals("rc-m", UserKbController.pickDefaultConnection(
                List.of(conn("rc-x", "fastgpt", "disabled"), conn("rc-m", "mineru", "active")),
                "rc-x").getId(), "配置的连接已停用 → 跳过它回落（禁用 fastgpt 也不得选中）");
    }

    // ── 内置优先级（既有行为回归锁） ──

    @Test
    void withFastgptPrefersFastgpt_orderIndependent() {
        // mineru 排前面也不能抢走 fastgpt 的默认位
        RagConnectionEntity mineru = conn("rc-m", "mineru", "active");
        RagConnectionEntity fastgpt = conn("rc-f", "fastgpt", "active");
        assertEquals("rc-f", UserKbController.pickDefaultConnection(
                List.of(mineru, fastgpt), null).getId());
        assertEquals("rc-f", UserKbController.pickDefaultConnection(
                List.of(fastgpt, mineru), null).getId());
    }

    @Test
    void withoutFastgptFallsBackToMineru() {
        assertEquals("rc-m", UserKbController.pickDefaultConnection(List.of(
                conn("rc-m", "mineru", "active"),
                conn("rc-r", "ragflow", "active")), null).getId());
    }

    @Test
    void nonActiveNeverAccepted() {
        assertNull(UserKbController.pickDefaultConnection(List.of(
                conn("rc-f", "fastgpt", "disabled"),
                conn("rc-m", "mineru", "inactive")), null));
        assertNull(UserKbController.pickDefaultConnection(List.of(
                conn("rc-f", "fastgpt", "disabled")), "rc-f"), "配置指向停用连接=失效回落，此处无回落目标 → null");
    }

    @Test
    void blankAndNullSafe() {
        assertNull(UserKbController.pickDefaultConnection(List.of(), null));
        assertNull(UserKbController.pickDefaultConnection(null, null));
        assertNull(UserKbController.pickDefaultConnection(null, "rc-anything"));
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 优化中心入口锚点集锁（2026-10-15 用户拍板 B「所有状态都要能进气泡」）。
 *
 * <p>背景：{@code OC_ENTRY_ANCHORS} 决定哪些 anchor 的按钮组发射后并列追加「🧾 优化中心」组。
 * 它同时是前端「接下来行」{@code optCenterAvailable} 的唯一信号源（前端由消息流里有无
 * {@code optimization_center} 组派生）——少一个锚点，该状态下的优化中心入口就整块消失，
 * 且前端零报错、零日志，纯静默。optimize_done 正属此类：后端早已发射（WriteChapterTool
 * 优化路径），此前不在集内，优化刚完成的时刻反而没有优化中心入口。
 *
 * <p>为什么锁字面量而不是跑编排：本类要锁的就是「版本受控的锚点全集」本身——只要集合被增删，
 * 无论出于什么理由都会红，改动者必须显式改本表并说明。这与前端
 * {@code dryrun/user/tests/nextStepRow.test.tsx} 的「锚点标签全集锁」互为双向锁：
 * 那边锁「后端能下发的锚点都有前缀标签」，这边锁「集内容与那份清单一致」。
 * 反射先例：{@link com.openjiuwen.lead.config.TokenRecordingInvokeWrappingDefaultLockTest}。
 */
class OrchestratorControllerAnchorLockTest {
    @SuppressWarnings("unchecked")
    private static Set<String> anchors() throws Exception {
        Field f = OrchestratorController.class.getDeclaredField("OC_ENTRY_ANCHORS");
        f.setAccessible(true);
        return (Set<String>) f.get(null);
    }

    @Test
    void optimizationCenterEntryAnchorSet_sevenAnchorsAllLocked() throws Exception {
        assertEquals(
            new TreeSet<>(Set.of(
                "qa_result", "optimize_list", "optimize_done", "rating_result",
                "rewrite_plan", "report_done", "rewrite_done")),
            new TreeSet<>(anchors()),
            "锚点集变更=优化中心入口在某些状态下静默消失（前端 optCenterAvailable 由此派生）。"
                + "若确需增删，请同步前端 dryrun/user/src/components/QuickActions.tsx 的 ANCHOR_LABELS "
                + "（后端能下发的锚点必须都有前缀标签，否则整组渲染无前缀）并说明理由。");
    }

    @Test
    void anchorSetExcludesOptimizationCenterItself_preventsRecursion() throws Exception {
        assertFalse(anchors().contains("optimization_center"),
            "optimization_center 若在集内，追加会走同一 sink lambda 自我触发，无限递归");
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 统一知识库多选——KB 名单决策 + 绑定值归一 红绿锁（2026-10-09，static 纯函数直测）。
 *
 * <p>契约（spec：doc/plans/知识库选库简化与材料事件补链-spec-2026-10-09.md D1-D5）：
 * <ul>
 *   <li>sessionKbDecision（def 库 ∪ 会话绑定集）：绑定集多选全并入、与 def 同名去重幂等、
 *       保序（LinkedHashSet）；绑定集已由调用方 sessionKbNames 逐个活查过滤失效库（不回落——
 *       A 库失效的会话回落全量=串进 B 公司资料）；<b>空绑定集=仅 def 库</b>（拍板「不勾库=仅
 *       智能体自带库」，旧「未绑定全量并入用户私有库」分支已删）</li>
 *   <li>normalizeSelectedKbValue（单库归一，绑定集逐个复用）："user:库名" 须属当前用户 active
 *       私有库（防越权）；平台库名须 active+挂连接；非法 → null（绑定静默失效不阻断聊天）</li>
 * </ul>
 */
class OrchestratorControllerSessionKbTest {
    private static final List<String> DEF_KBS = List.of("行业政策", "投价方法论");
    // ── normalizeSelectedKbValue：绑定值校验+归一（绑定集逐个复用）──

    private static final Set<String> OWNED = Set.of("A公司资料库", "B公司资料库");
    private static final Set<String> PLATFORM = Set.of("行业政策", "投价方法论");

    // ── sessionKbDecision（2 参）：def ∪ 绑定集 ──

    @Test
    void multiBinding_allMergedDedupKeepsOrder() {
        // 统一多选核心：私有库+平台库混选，全部并入，顺序 def 在前、绑定集按绑定序
        List<String> out = OrchestratorController.sessionKbDecision(
                DEF_KBS, List.of("user:示例资料库", "智能研调"));
        assertEquals(List.of("行业政策", "投价方法论", "user:示例资料库", "智能研调"), out,
                "绑定集多选全并入，LinkedHashSet 保序去重");
    }

    @Test
    void zeroBinding_onlyDefKbs() {
        // 2026-10-09 拍板：「不勾库=仅智能体自带库」——旧「未绑定全量并入用户私有库」分支删除
        List<String> out = OrchestratorController.sessionKbDecision(DEF_KBS, List.of());
        assertEquals(DEF_KBS, out,
                "空绑定集 → 仅 def 库（不再全量并入用户库，多库隔离语义下全量并入必串数据）");
    }

    @Test
    void bindingSetSameNameAsDef_dedupIdempotent() {
        // 平台库绑定 def 已勾的公共库 = 幂等（Set 去重）
        List<String> out = OrchestratorController.sessionKbDecision(
                DEF_KBS, List.of("行业政策", "user:示例资料库"));
        assertEquals(List.of("行业政策", "投价方法论", "user:示例资料库"), out,
                "绑定集与 def 库同名时 Set 去重");
    }

    @Test
    void defKbsEmpty_bindingSetMergedAnyway() {
        // def 未勾任何公共 KB 的智能体（纯绑定库检索场景）
        List<String> out = OrchestratorController.sessionKbDecision(
                List.of(), List.of("user:B公司资料库"));
        assertEquals(List.of("user:B公司资料库"), out);
    }
    @Test
    void normalize_ownPrivateKb_passesAsIs() {
        assertEquals(Optional.of("user:A公司资料库"), OrchestratorController.normalizeSelectedKbValue(
                "user:A公司资料库", OWNED, PLATFORM));
        assertEquals(Optional.of("user:B公司资料库"), OrchestratorController.normalizeSelectedKbValue(
                "  user:B公司资料库  ", OWNED, PLATFORM), "首尾空白应被 trim 后校验");
    }

    @Test
    void normalize_unauthorizedPrivateKb_rejected() {
        // 防越权核心：别人的私有库名（不在当前用户 active 集合内）不得绑定——
        // InternalKbClient.Factory.create 按名全局查，归属把关必须在这层做
        assertTrue(OrchestratorController.normalizeSelectedKbValue(
                "user:别人的库", OWNED, PLATFORM).isEmpty(), "不属于自己的私有库必须拒绝");
        assertTrue(OrchestratorController.normalizeSelectedKbValue(
                "user:已删除的库", OWNED, PLATFORM).isEmpty(), "已删/停用的库不在 active 集合，拒绝");
    }

    @Test
    void normalize_platformKb_routedByPrefix() {
        assertEquals(Optional.of("行业政策"), OrchestratorController.normalizeSelectedKbValue(
                "行业政策", OWNED, PLATFORM), "active+挂连接的平台库直接通过（D4 无权限限制）");
        assertTrue(OrchestratorController.normalizeSelectedKbValue(
                "未挂连接的库", OWNED, PLATFORM).isEmpty(), "平台库未挂连接（不可检索）拒绝");
        assertTrue(OrchestratorController.normalizeSelectedKbValue(
                "A公司资料库", OWNED, PLATFORM).isEmpty(),
                "私有库名不带 user: 前缀按平台库口径校验——不在平台集合即拒");
    }

    @Test
    void normalize_blankAndBarePrefix_nullSafe() {
        assertTrue(OrchestratorController.normalizeSelectedKbValue(null, OWNED, PLATFORM).isEmpty());
        assertTrue(OrchestratorController.normalizeSelectedKbValue("  ", OWNED, PLATFORM).isEmpty());
        assertTrue(OrchestratorController.normalizeSelectedKbValue("user:", OWNED, PLATFORM).isEmpty(),
                "裸前缀无库名拒绝");
        assertTrue(OrchestratorController.normalizeSelectedKbValue(
                "user:任何库", null, PLATFORM).isEmpty(), "归属域为空（无 userId）私有库一律不认");
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.conversation;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 报告名落库判据红绿锁（2026-10-10 报告名）：
 * {@link ConversationService#shouldSetReportSubjectIfAbsent}（首次落库，start_report 用）与
 * {@link ConversationService#shouldUpdateReportSubject}（覆盖写，set_report_title 用户改名用）——
 * start_report 受理时模型自拟的 topic 落 conversation.report_subject，供中栏报告名
 * （会话标题 title 落的是用户原话「写下示例科技公司的尽调报告」，不适合当报告名）。
 *
 * <p><b>两条口径</b>（2026-10-10 用户定）：报告名一旦确定就不再自动变动——续写/重写会带同一
 * topic 再次受理，只走 {@code saveIfAbsent}，不会改掉已定的名字；**只有用户明确要求**
 * （set_report_title → {@code save} 覆盖写）能改。
 *
 * <p>为什么覆盖写还要有「不写」的两条：<b>空名不落</b>=不覆盖已有干净值；
 * <b>同值不写</b>=免无谓 {@code @UpdateTimestamp} 抖动，
 * 否则每轮都把会话的「最近更新」时间推后（会话列表排序/跨会话续写取数都看它）。
 */
class ConversationServiceReportSubjectTest {
    // ── 首次落库（start_report）：只在还没有报告名时写 ──
    @Test
    void firstSave_currentBlank_writes() {
        assertTrue(ConversationService.shouldSetReportSubjectIfAbsent(null, "示例科技公司尽职调查报告"));
        assertTrue(ConversationService.shouldSetReportSubjectIfAbsent("", "示例科技公司尽职调查报告"));
        assertTrue(ConversationService.shouldSetReportSubjectIfAbsent("   ", "示例科技公司尽职调查报告"));
    }

    @Test
    void firstSave_existingReportName_noWrite_titleFrozenAfterDetermined() {
        assertFalse(ConversationService.shouldSetReportSubjectIfAbsent(
            "示例科技公司尽职调查报告", "示例科技公司2025年度尽职调查报告"));
        assertFalse(ConversationService.shouldSetReportSubjectIfAbsent(
            "示例科技公司尽职调查报告", "示例科技公司尽职调查报告"));
    }

    @Test
    void firstSave_incomingBlank_noWrite() {
        assertFalse(ConversationService.shouldSetReportSubjectIfAbsent(null, null));
        assertFalse(ConversationService.shouldSetReportSubjectIfAbsent(null, ""));
        assertFalse(ConversationService.shouldSetReportSubjectIfAbsent(null, "   "));
    }

    // ── 覆盖写（set_report_title）：用户明确要求改名 ──

    @Test
    void userRename_firstSave_writes() {
        assertTrue(ConversationService.shouldUpdateReportSubject(null, "示例科技公司尽职调查报告"));
        assertTrue(ConversationService.shouldUpdateReportSubject("", "示例科技公司尽职调查报告"));
    }

    @Test
    void userRename_topicChanged_writes() {
        assertTrue(ConversationService.shouldUpdateReportSubject("示例家电公司尽调报告", "示例科技公司尽职调查报告"));
    }

    @Test
    void userRename_sameValue_noWrite() {
        assertFalse(ConversationService.shouldUpdateReportSubject("示例科技公司尽职调查报告", "示例科技公司尽职调查报告"));
    }

    @Test
    void userRename_blankTopic_noWrite_doesNotOverwriteCleanValue() {
        assertFalse(ConversationService.shouldUpdateReportSubject("示例科技公司尽职调查报告", null));
        assertFalse(ConversationService.shouldUpdateReportSubject("示例科技公司尽职调查报告", ""));
        assertFalse(ConversationService.shouldUpdateReportSubject("示例科技公司尽职调查报告", "   "));
    }

    // ── 报告名取值口径（导出用）：report_subject 优先 → 会话标题 → null ──

    @Test
    void reportName_withTopic_takesTopic() {
        assertEquals("示例科技公司尽职调查报告",
            ConversationService.pickReportName("示例科技公司尽职调查报告", "写下示例科技公司的尽调报告").orElse(null));
    }

    @Test
    void reportName_withoutTopic_fallsBackToConversationTitle() {
        assertEquals("写下示例科技公司的尽调报告",
            ConversationService.pickReportName(null, "写下示例科技公司的尽调报告").orElse(null));
        assertEquals("写下示例科技公司的尽调报告",
            ConversationService.pickReportName("", "写下示例科技公司的尽调报告").orElse(null));
        assertEquals("写下示例科技公司的尽调报告",
            ConversationService.pickReportName("   ", "写下示例科技公司的尽调报告").orElse(null));
    }

    @Test
    void reportName_bothBlank_returnsEmptyForCallerScenarioNameFallback() {
        assertTrue(ConversationService.pickReportName(null, null).isEmpty());
        assertTrue(ConversationService.pickReportName("", "   ").isEmpty());
    }

    @Test
    void reportName_trimsSurroundingWhitespace() {
        assertEquals("示例科技公司尽职调查报告",
            ConversationService.pickReportName("  示例科技公司尽职调查报告  ", "x").orElse(null));
    }
}

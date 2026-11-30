/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.eta;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 管理面报告标题口径红绿锁（2026-10-10）：
 * {@link ReportWritingStatsController#resolveReportTitle}（纯函数）——管理面「写作统计」的
 * 报告标题优先取 {@code conversation.report_subject}，空则回落 {@code conversation.title}。
 *
 * <p>为什么要与中栏报告名同源：会话标题落的是**用户原话**（如「写下示例科技公司的尽调报告」），
 * 管理面直接 join {@code conversation.title} 会显示成用户原话，与中栏报告名（report-outline 的
 * {@code subject}）不一致。
 */
class ReportWritingStatsTitleTest {
    @Test
    void reportSubjectPresent_takesSubject() {
        assertEquals("示例科技公司尽职调查报告",
            ReportWritingStatsController.resolveReportTitle("示例科技公司尽职调查报告", "写下示例科技公司的尽调报告"));
    }

    @Test
    void noReportSubject_fallsBackToConversationTitle() {
        assertEquals("写下示例科技公司的尽调报告",
            ReportWritingStatsController.resolveReportTitle(null, "写下示例科技公司的尽调报告"));
    }

    @Test
    void blankSubject_fallsBackToConversationTitle() {
        assertEquals("写下示例科技公司的尽调报告",
            ReportWritingStatsController.resolveReportTitle("", "写下示例科技公司的尽调报告"));
        assertEquals("写下示例科技公司的尽调报告",
            ReportWritingStatsController.resolveReportTitle("   ", "写下示例科技公司的尽调报告"));
    }

    @Test
    void bothBlank_fallsBackAsIsWithoutFabricatingValue() {
        // 回落项原样透传（与改动前 join conversation.title 的行为逐字一致；前端 `title || sessionId` 兜底）
        assertNull(ReportWritingStatsController.resolveReportTitle(null, null));
        assertEquals("", ReportWritingStatsController.resolveReportTitle("", ""));
    }
}

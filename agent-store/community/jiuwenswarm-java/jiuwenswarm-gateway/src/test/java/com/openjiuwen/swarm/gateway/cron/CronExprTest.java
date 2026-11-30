/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.cron;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/**
 * 单元测试：{@link CronExpr} 的 cron 表达式解析与校验逻辑。
 *
 * <p>对齐 Python {@code cron/cron_expr.py} 的行为预期。
 *
 * @since 0.2.0
 */
class CronExprTest {

    // ── cronFieldCount ─────────────────────────────────

    @Test
    void cronFieldCount_null_returnsZero() {
        assertEquals(0, CronExpr.cronFieldCount(null));
    }

    @Test
    void cronFieldCount_empty_returnsZero() {
        assertEquals(0, CronExpr.cronFieldCount(""));
    }

    @Test
    void cronFieldCount_sevenFields_returnsSeven() {
        assertEquals(7, CronExpr.cronFieldCount("0 30 9 * * ? 2026"));
    }

    @Test
    void cronFieldCount_fiveFields_returnsFive() {
        assertEquals(5, CronExpr.cronFieldCount("0 30 9 * *"));
    }

    @Test
    void cronFieldCount_extraSpaces_countsCorrectly() {
        assertEquals(7, CronExpr.cronFieldCount("  0   30  9   *   *   ?   2026  "));
    }

    // ── isoToSevenFieldCron ────────────────────────────

    @Test
    void isoToSevenFieldCron_zSuffix_convertsToUtc() {
        // 2026-01-15T10:30:45Z → UTC（原样）
        String result = CronExpr.isoToSevenFieldCron("2026-01-15T10:30:45Z", "UTC");
        assertEquals("45 30 10 15 1 ? 2026", result);
    }

    @Test
    void isoToSevenFieldCron_timezoneShift_convertsCorrectly() {
        // 2026-01-15T10:30:00Z → Asia/Shanghai (UTC+8) → 18:30:00
        String result = CronExpr.isoToSevenFieldCron("2026-01-15T10:30:00Z", "Asia/Shanghai");
        assertEquals("0 30 18 15 1 ? 2026", result);
    }

    @Test
    void isoToSevenFieldCron_withOffset_parsesDirectly() {
        String result = CronExpr.isoToSevenFieldCron("2026-06-01T08:00:00+08:00", "Asia/Shanghai");
        assertEquals("0 0 8 1 6 ? 2026", result);
    }

    @Test
    void isoToSevenFieldCron_nullInput_throws() {
        assertThrows(IllegalArgumentException.class, () -> CronExpr.isoToSevenFieldCron(null, "UTC"));
    }

    @Test
    void isoToSevenFieldCron_emptyInput_throws() {
        assertThrows(IllegalArgumentException.class, () -> CronExpr.isoToSevenFieldCron("", "UTC"));
    }

    // ── validateCronExpression ──────────────────────────

    @Test
    void validate_validSevenField_doesNotThrow() {
        assertDoesNotThrow(() -> CronExpr.validateCronExpression("0 30 9 * * ? 2026", "UTC"));
    }

    @Test
    void validate_nullExpr_throws() {
        assertThrows(IllegalArgumentException.class, () -> CronExpr.validateCronExpression(null, "UTC"));
    }

    @Test
    void validate_emptyExpr_throws() {
        assertThrows(IllegalArgumentException.class, () -> CronExpr.validateCronExpression("", "UTC"));
    }

    @Test
    void validate_fiveFields_throws() {
        assertThrows(IllegalArgumentException.class, () -> CronExpr.validateCronExpression("0 30 9 * *", "UTC"));
    }

    @Test
    void validate_invalidTimezone_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> CronExpr.validateCronExpression("0 30 9 * * ? 2026", "Not/A/Real/Zone"));
    }

    @Test
    void validate_invalidCronSyntax_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> CronExpr.validateCronExpression("0 30 999 * * ? 2026", "UTC"));
    }
}

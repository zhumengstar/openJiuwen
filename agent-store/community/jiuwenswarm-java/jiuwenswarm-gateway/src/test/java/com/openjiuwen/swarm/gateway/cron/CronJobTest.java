/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.cron;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * 单元测试：{@link CronTarget} 和 {@link CronJob} 的序列化/反序列化与静态校验方法。
 *
 * <p>对齐 Python {@code cron/models.py} 的行为预期。
 *
 * @since 0.2.0
 */
class CronJobTest {

    // ── CronTarget ─────────────────────────────────────

    @Test
    void cronTarget_toDict_roundTrip() {
        CronTarget target = new CronTarget("feishu", "session-123");
        Map<String, Object> dict = target.toDict();
        assertEquals("feishu", dict.get("channel_id"));
        assertEquals("session-123", dict.get("session_id"));

        CronTarget restored = CronTarget.fromDict(dict);
        assertEquals(target.getChannelId(), restored.getChannelId());
        assertEquals(target.getSessionId(), restored.getSessionId());
    }

    @Test
    void cronTarget_fromDict_missingChannelId_throws() {
        Map<String, Object> data = Map.of("session_id", "s1");
        assertThrows(IllegalArgumentException.class, () -> CronTarget.fromDict(data));
    }

    @Test
    void cronTarget_fromDict_blankChannelId_throws() {
        Map<String, Object> data = Map.of("channel_id", "  ");
        assertThrows(IllegalArgumentException.class, () -> CronTarget.fromDict(data));
    }

    @Test
    void cronTarget_fromDict_nullSessionId_ok() {
        Map<String, Object> data = Map.of("channel_id", "web");
        CronTarget target = CronTarget.fromDict(data);
        assertEquals("web", target.getChannelId());
        assertNull(target.getSessionId());
    }

    @Test
    void cronTarget_stripsWhitespace() {
        CronTarget target = new CronTarget("  feishu  ", "  s1  ");
        assertEquals("feishu", target.getChannelId());
        assertEquals("s1", target.getSessionId());
    }

    // ── CronJob.isValidTargetChannelId ─────────────────

    @Test
    void isValidChannelId_null_returnsFalse() {
        assertFalse(CronJob.isValidTargetChannelId(null));
    }

    @Test
    void isValidChannelId_empty_returnsFalse() {
        assertFalse(CronJob.isValidTargetChannelId(""));
    }

    @Test
    void isValidChannelId_web_returnsTrue() {
        assertTrue(CronJob.isValidTargetChannelId("web"));
    }

    @Test
    void isValidChannelId_feishu_returnsTrue() {
        assertTrue(CronJob.isValidTargetChannelId("feishu"));
    }

    @Test
    void isValidChannelId_feishuEnterpriseWithAppId_returnsTrue() {
        assertTrue(CronJob.isValidTargetChannelId("feishu_enterprise:cli_a1b2c3"));
    }

    @Test
    void isValidChannelId_feishuEnterpriseWithoutAppId_returnsFalse() {
        assertFalse(CronJob.isValidTargetChannelId("feishu_enterprise:"));
    }

    @Test
    void isValidChannelId_unknown_returnsFalse() {
        assertFalse(CronJob.isValidTargetChannelId("unknown_channel"));
    }

    // ── CronJob.normalizeTargetChannelIdOrDefault ───────

    @Test
    void normalizeChannelId_null_returnsDefault() {
        assertEquals("web", CronJob.normalizeTargetChannelIdOrDefault(null));
    }

    @Test
    void normalizeChannelId_empty_returnsDefault() {
        assertEquals("web", CronJob.normalizeTargetChannelIdOrDefault(""));
    }

    @Test
    void normalizeChannelId_valid_returnsNormalized() {
        assertEquals("feishu", CronJob.normalizeTargetChannelIdOrDefault("feishu"));
    }

    @Test
    void normalizeChannelId_feishuEnterpriseWithAppId_returnsAsIs() {
        assertEquals("feishu_enterprise:cli_a1b2c3",
                CronJob.normalizeTargetChannelIdOrDefault("feishu_enterprise:cli_a1b2c3"));
    }

    @Test
    void normalizeChannelId_feishuEnterpriseWithoutAppId_returnsDefault() {
        assertEquals("web", CronJob.normalizeTargetChannelIdOrDefault("feishu_enterprise:"));
    }

    @Test
    void normalizeChannelId_unknown_returnsDefault() {
        assertEquals("web", CronJob.normalizeTargetChannelIdOrDefault("unknown_channel"));
    }

    @Test
    void normalizeChannelId_withCustomDefault() {
        assertEquals("feishu", CronJob.normalizeTargetChannelIdOrDefault(null, "feishu"));
    }
}

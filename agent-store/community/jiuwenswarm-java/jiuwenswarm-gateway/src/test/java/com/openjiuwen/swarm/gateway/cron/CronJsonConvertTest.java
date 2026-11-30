/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.cron;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * 单元测试：{@link CronJsonConvert} 的双向转换逻辑。
 *
 * <p>对齐 Python {@code cron_json_convert.py} 中 flat ↔ OpenClaw 格式转换。
 *
 * @since 0.2.0
 */
class CronJsonConvertTest {

    // ── convertCronJobDictToFlat ───────────────────────

    @Test
    void convertToFlat_nullOrEmpty_returnsEmpty() {
        assertEquals(Map.of(), CronJsonConvert.convertCronJobDictToFlat(null));
        assertEquals(Map.of(), CronJsonConvert.convertCronJobDictToFlat(new LinkedHashMap<>()));
    }

    @Test
    void convertToFlat_alreadyFlat_returnsUnchanged() {
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("cron_expr", "0 9 * * *");
        flat.put("timezone", "Asia/Shanghai");
        flat.put("name", "test_job");
        Map<String, Object> result = CronJsonConvert.convertCronJobDictToFlat(flat);
        assertSame(flat, result);
    }

    @Test
    void convertToFlat_cronSchedule_extractsFields() {
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("id", "job1");
        nested.put("name", "daily_report");
        nested.put("enabled", true);
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("kind", "cron");
        schedule.put("expr", "0 9 * * 1-5");
        schedule.put("tz", "Asia/Shanghai");
        nested.put("schedule", schedule);
        nested.put("description", "daily report");
        Map<String, Object> delivery = new LinkedHashMap<>();
        delivery.put("channel", "webchat");
        nested.put("delivery", delivery);
        nested.put("created_at", 1700000000.0);
        nested.put("updated_at", 1700100000.0);

        Map<String, Object> result = CronJsonConvert.convertCronJobDictToFlat(nested);

        assertEquals("job1", result.get("id"));
        assertEquals("daily_report", result.get("name"));
        assertEquals(true, result.get("enabled"));
        assertEquals("0 9 * * 1-5", result.get("cron_expr"));
        assertEquals("Asia/Shanghai", result.get("timezone"));
        assertEquals(300, result.get("wake_offset_seconds"));
        assertEquals("daily report", result.get("description"));
        // webchat → web
        assertEquals("web", result.get("targets"));
        assertEquals(1700000000.0, result.get("created_at"));
        assertEquals(1700100000.0, result.get("updated_at"));
    }

    @Test
    void convertToFlat_atSchedule_convertsIsoToCron() {
        Map<String, Object> nested = new LinkedHashMap<>();
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("kind", "at");
        // ISO 时间必须带偏移量，否则 ZonedDateTime.parse 会抛异常 → catch → 返回原始数据
        schedule.put("at", "2026-03-20T09:00:00+08:00");
        schedule.put("tz", "Asia/Shanghai");
        nested.put("schedule", schedule);
        nested.put("delivery", Map.of("channel", "feishu_enterprise:cli_test"));

        Map<String, Object> result = CronJsonConvert.convertCronJobDictToFlat(nested);

        assertNotNull(result.get("cron_expr"));
        assertEquals("Asia/Shanghai", result.get("timezone"));
        // feishu_enterprise: 不在映射表中，保持原值
        assertEquals("feishu_enterprise:cli_test", result.get("targets"));
    }

    @Test
    void convertToFlat_unknownScheduleKind_returnsOriginal() {
        Map<String, Object> nested = new LinkedHashMap<>();
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("kind", "unknown");
        nested.put("schedule", schedule);

        Map<String, Object> result = CronJsonConvert.convertCronJobDictToFlat(nested);
        assertSame(nested, result);
    }

    @Test
    void convertToFlat_noSchedule_returnsOriginal() {
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("name", "no_schedule_job");

        Map<String, Object> result = CronJsonConvert.convertCronJobDictToFlat(nested);
        assertSame(nested, result);
    }

    @Test
    void convertToFlat_payloadSystemEventText_usedAsDescription() {
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("name", "job_name");
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("kind", "cron");
        schedule.put("expr", "0 9 * * *");
        schedule.put("tz", "UTC");
        nested.put("schedule", schedule);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("kind", "systemEvent");
        payload.put("text", "payload description");
        nested.put("payload", payload);

        Map<String, Object> result = CronJsonConvert.convertCronJobDictToFlat(nested);
        assertEquals("payload description", result.get("description"));
    }

    @Test
    void convertToFlat_noDelivery_usesTargetsField() {
        Map<String, Object> nested = new LinkedHashMap<>();
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("kind", "cron");
        schedule.put("expr", "0 9 * * *");
        schedule.put("tz", "UTC");
        nested.put("schedule", schedule);
        nested.put("targets", "webchat");

        Map<String, Object> result = CronJsonConvert.convertCronJobDictToFlat(nested);
        assertEquals("web", result.get("targets"));
    }

    @Test
    void convertToFlat_enabledMissing_defaultsTrue() {
        Map<String, Object> nested = new LinkedHashMap<>();
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("kind", "cron");
        schedule.put("expr", "0 9 * * *");
        schedule.put("tz", "UTC");
        nested.put("schedule", schedule);

        Map<String, Object> result = CronJsonConvert.convertCronJobDictToFlat(nested);
        assertEquals(true, result.get("enabled"));
    }

    @Test
    void convertToFlat_createdAtMs_convertedToFloat() {
        Map<String, Object> nested = new LinkedHashMap<>();
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("kind", "cron");
        schedule.put("expr", "0 9 * * *");
        schedule.put("tz", "UTC");
        nested.put("schedule", schedule);
        nested.put("createdAtMs", 1700000000000L);

        Map<String, Object> result = CronJsonConvert.convertCronJobDictToFlat(nested);
        // createdAtMs / 1000 → 1700000000.0
        assertEquals(1700000000.0, result.get("created_at"));
    }

    // ── convertFlatCronJobToOpenClawDict ──────────────

    @Test
    void convertToOpenClaw_basicFlatJob_returnsNestedFormat() {
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("id", "job1");
        flat.put("name", "test_job");
        flat.put("enabled", true);
        flat.put("cron_expr", "0 9 * * 1-5");
        flat.put("timezone", "Asia/Shanghai");
        flat.put("description", "daily report");
        flat.put("targets", "web");
        flat.put("created_at", 1700000000.0);
        flat.put("updated_at", 1700100000.0);

        Map<String, Object> result = CronJsonConvert.convertFlatCronJobToOpenClawDict(flat);

        assertEquals("job1", result.get("id"));
        assertEquals("test_job", result.get("name"));
        assertEquals(true, result.get("enabled"));
        assertEquals("daily report", result.get("description"));

        @SuppressWarnings("unchecked")
        Map<String, Object> schedule = (Map<String, Object>) result.get("schedule");
        assertEquals("cron", schedule.get("kind"));
        assertEquals("0 9 * * 1-5", schedule.get("expr"));
        assertEquals("Asia/Shanghai", schedule.get("tz"));
        assertEquals(0, schedule.get("staggerMs"));

        assertEquals("main", result.get("sessionTarget"));
        assertEquals("now", result.get("wakeMode"));

        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) result.get("payload");
        assertEquals("systemEvent", payload.get("kind"));
        assertEquals("daily report", payload.get("text"));

        @SuppressWarnings("unchecked")
        Map<String, Object> delivery = (Map<String, Object>) result.get("delivery");
        assertEquals("announce", delivery.get("mode"));
        // web → webchat
        assertEquals("webchat", delivery.get("channel"));

        assertEquals(1700000000000L, result.get("createdAtMs"));
        assertEquals(1700100000000L, result.get("updatedAtMs"));
    }

    @Test
    void convertToOpenClaw_webTarget_mapsToWebchat() {
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("cron_expr", "0 9 * * *");
        flat.put("timezone", "UTC");
        flat.put("targets", "web");

        Map<String, Object> result = CronJsonConvert.convertFlatCronJobToOpenClawDict(flat);
        @SuppressWarnings("unchecked")
        Map<String, Object> delivery = (Map<String, Object>) result.get("delivery");
        assertEquals("webchat", delivery.get("channel"));
    }

    @Test
    void convertToOpenClaw_unknownTarget_keepsAsIs() {
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("cron_expr", "0 9 * * *");
        flat.put("timezone", "UTC");
        flat.put("targets", "feishu_enterprise:cli_test");

        Map<String, Object> result = CronJsonConvert.convertFlatCronJobToOpenClawDict(flat);
        @SuppressWarnings("unchecked")
        Map<String, Object> delivery = (Map<String, Object>) result.get("delivery");
        assertEquals("feishu_enterprise:cli_test", delivery.get("channel"));
    }

    @Test
    void convertToOpenClaw_emptyTarget_staysEmpty() {
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("cron_expr", "0 9 * * *");
        flat.put("timezone", "UTC");
        flat.put("targets", "");

        Map<String, Object> result = CronJsonConvert.convertFlatCronJobToOpenClawDict(flat);
        @SuppressWarnings("unchecked")
        Map<String, Object> delivery = (Map<String, Object>) result.get("delivery");
        assertEquals("", delivery.get("channel"));
    }

    @Test
    void convertToOpenClaw_nullTarget_staysEmpty() {
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("cron_expr", "0 9 * * *");
        flat.put("timezone", "UTC");

        Map<String, Object> result = CronJsonConvert.convertFlatCronJobToOpenClawDict(flat);
        @SuppressWarnings("unchecked")
        Map<String, Object> delivery = (Map<String, Object>) result.get("delivery");
        assertEquals("", delivery.get("channel"));
    }

    @Test
    void convertToOpenClaw_enabledMissing_defaultsTrue() {
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("cron_expr", "0 9 * * *");
        flat.put("timezone", "UTC");

        Map<String, Object> result = CronJsonConvert.convertFlatCronJobToOpenClawDict(flat);
        assertEquals(true, result.get("enabled"));
    }

    @Test
    void convertToOpenClaw_deleteAfterRunMissing_defaultsFalse() {
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("cron_expr", "0 9 * * *");
        flat.put("timezone", "UTC");

        Map<String, Object> result = CronJsonConvert.convertFlatCronJobToOpenClawDict(flat);
        assertEquals(false, result.get("deleteAfterRun"));
    }

    @Test
    void convertToOpenClaw_deleteAfterRunTrue_preserved() {
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("cron_expr", "0 9 * * *");
        flat.put("timezone", "UTC");
        flat.put("delete_after_run", true);

        Map<String, Object> result = CronJsonConvert.convertFlatCronJobToOpenClawDict(flat);
        assertEquals(true, result.get("deleteAfterRun"));
    }

    @Test
    void convertToOpenClaw_noTimestamps_omitsCreatedAtMsAndUpdatedAtMs() {
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("cron_expr", "0 9 * * *");
        flat.put("timezone", "UTC");

        Map<String, Object> result = CronJsonConvert.convertFlatCronJobToOpenClawDict(flat);
        assertFalse(result.containsKey("createdAtMs"));
        assertFalse(result.containsKey("updatedAtMs"));
    }

    @Test
    void convertToOpenClaw_descriptionMissing_defaultsEmpty() {
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("cron_expr", "0 9 * * *");
        flat.put("timezone", "UTC");

        Map<String, Object> result = CronJsonConvert.convertFlatCronJobToOpenClawDict(flat);
        assertEquals("", result.get("description"));
    }

    // ── 往返测试（round-trip）──────────────────────────

    @Test
    void roundTrip_flatToOpenClawToFlat_recoversCoreFields() {
        Map<String, Object> originalFlat = new LinkedHashMap<>();
        originalFlat.put("id", "job_rt");
        originalFlat.put("name", "round_trip_job");
        originalFlat.put("enabled", true);
        originalFlat.put("cron_expr", "0 9 * * 1-5");
        originalFlat.put("timezone", "Asia/Shanghai");
        originalFlat.put("description", "round trip test");
        originalFlat.put("targets", "web");
        originalFlat.put("created_at", 1700000000.0);
        originalFlat.put("updated_at", 1700100000.0);

        Map<String, Object> openClaw = CronJsonConvert.convertFlatCronJobToOpenClawDict(originalFlat);
        Map<String, Object> backToFlat = CronJsonConvert.convertCronJobDictToFlat(openClaw);

        assertEquals("job_rt", backToFlat.get("id"));
        assertEquals("round_trip_job", backToFlat.get("name"));
        assertEquals(true, backToFlat.get("enabled"));
        assertEquals("0 9 * * 1-5", backToFlat.get("cron_expr"));
        assertEquals("Asia/Shanghai", backToFlat.get("timezone"));
        assertEquals("round trip test", backToFlat.get("description"));
        assertEquals("web", backToFlat.get("targets"));
        assertEquals(1700000000.0, backToFlat.get("created_at"));
        assertEquals(1700100000.0, backToFlat.get("updated_at"));
    }
}

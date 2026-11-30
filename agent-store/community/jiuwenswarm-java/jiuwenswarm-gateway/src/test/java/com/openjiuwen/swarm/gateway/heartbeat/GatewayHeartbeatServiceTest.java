/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.heartbeat;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * 单元测试：{@link GatewayHeartbeatService} 的静态方法。
 *
 * <p>对齐 Python {@code heartbeat_service.py} 中 {@code normalize_active_hours} 的行为预期。
 *
 * @since 0.2.0
 */
class GatewayHeartbeatServiceTest {

    // ── normalizeActiveHours ──────────────────────────
    //
    // 方法签名是 Map<String, String>，value 始终是 String。
    // 代码里的 instanceof Number 分支实际不会被触发（dead code），
    // String value 走 else 分支原样返回。

    @Test
    void normalizeActiveHours_null_returnsNull() {
        assertNull(GatewayHeartbeatService.normalizeActiveHours(null));
    }

    @Test
    void normalizeActiveHours_empty_returnsEmpty() {
        Map<String, String> empty = new LinkedHashMap<>();
        Map<String, String> result = GatewayHeartbeatService.normalizeActiveHours(empty);
        assertTrue(result.isEmpty());
    }

    @Test
    void normalizeActiveHours_hhmmString_keptAsIs() {
        Map<String, String> input = new LinkedHashMap<>();
        input.put("start", "09:00");
        input.put("end", "18:00");
        Map<String, String> result = GatewayHeartbeatService.normalizeActiveHours(input);
        assertEquals("09:00", result.get("start"));
        assertEquals("18:00", result.get("end"));
    }

    @Test
    void normalizeActiveHours_nullValue_convertedToEmpty() {
        Map<String, String> input = new LinkedHashMap<>();
        input.put("start", null);
        Map<String, String> result = GatewayHeartbeatService.normalizeActiveHours(input);
        assertEquals("", result.get("start"));
    }

    @Test
    void normalizeActiveHours_nonHHMMString_keptAsIs() {
        Map<String, String> input = new LinkedHashMap<>();
        input.put("start", "540");
        Map<String, String> result = GatewayHeartbeatService.normalizeActiveHours(input);
        // String 值走 else 分支，原样返回
        assertEquals("540", result.get("start"));
    }

    @Test
    void normalizeActiveHours_mixedNullAndNonNull_nullBecomesEmpty() {
        Map<String, String> input = new LinkedHashMap<>();
        input.put("start", "09:00");
        input.put("end", null);
        Map<String, String> result = GatewayHeartbeatService.normalizeActiveHours(input);
        assertEquals("09:00", result.get("start"));
        assertEquals("", result.get("end"));
    }

    @Test
    void normalizeActiveHours_returnsNewMapInstance() {
        Map<String, String> input = new LinkedHashMap<>();
        input.put("start", "09:00");
        Map<String, String> result = GatewayHeartbeatService.normalizeActiveHours(input);
        assertNotSame(input, result);
    }
}

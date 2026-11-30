/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Timestamp tool — converts a timestamp to UTC+8 time format.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.timestamp_tool}.
 */
public final class TimestampTool {

    private static final Logger LOG = LoggerFactory.getLogger(TimestampTool.class);

    /** UTC+8 timezone (Asia/Shanghai). */
    private static final ZoneId UTC8 = ZoneId.of("Asia/Shanghai");

    /** Output format: YYYYMMdd HHmmss. */
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd HHmmss");

    private TimestampTool() {
    }

    /**
     * Convert a timestamp to standard UTC+8 time format. Supports both second-level
     * (10-digit) and millisecond-level (13-digit) timestamps.
     *
     * <p>Mirrors Python's {@code @tool convert_timestamp_to_utc8_time}.
     *
     * @param timestamp the timestamp (seconds or milliseconds)
     * @return content map with formatted time string
     */
    @ToolDefinition(
            name = "convert_timestamp_to_utc8_time",
            description = "将时间戳转换为标准 UTC+8 时间格式。支持秒级时间戳和毫秒级时间戳。\n\n"
                    + "输入参数：\n"
                    + "- timestamp: 时间戳（数字类型），可以是秒级（10位）或毫秒级（13位）\n\n"
                    + "输出格式：\n"
                    + "- YYYYMMDD hhmmss（例如：20240315 143000 表示 2024年3月15日 14:30:00 北京时间）\n\n"
                    + "重要说明：\n"
                    + "搜索日程工具（search_calendar_event）和搜索闹钟工具（search_alarm）等工具中返回结果如果包含时间戳。\n"
                    + "建议优先调用本时间戳转换工具，将时间戳转换为标准北京时间格式，再基于标准时间进行用户回答或下一步操作。\n\n"
                    + "示例：\n"
                    + "- 输入：1710498600（秒级）或 1710498600000（毫秒级）\n"
                    + "- 输出：20240315 143000"
    )
    public static Map<String, Object> convertTimestampToUtc8Time(Object timestamp) {
        if (timestamp == null) {
            throw new XiaoyiUtils.ToolInputError("缺少必需参数：timestamp");
        }

        double ts;
        if (timestamp instanceof Number) {
            ts = ((Number) timestamp).doubleValue();
        } else {
            try {
                ts = Double.parseDouble(String.valueOf(timestamp));
            } catch (NumberFormatException e) {
                throw new XiaoyiUtils.ToolInputError("timestamp 必须是数字类型");
            }
        }

        if (Double.isNaN(ts) || Double.isInfinite(ts)) {
            throw new XiaoyiUtils.ToolInputError("timestamp 不是有效数字");
        }

        double tsAbs = Math.abs(ts);
        String tsStr = String.valueOf((long) tsAbs);

        double timestampInMs;
        if (tsStr.length() == 13) {
            timestampInMs = ts;
        } else if (tsStr.length() == 10) {
            timestampInMs = ts * 1000;
        } else if (tsAbs > 1_000_000_000_000L) {
            timestampInMs = ts;
        } else {
            timestampInMs = ts * 1000;
        }

        try {
            Instant instant = Instant.ofEpochMilli((long) timestampInMs);
            ZonedDateTime dt = instant.atZone(UTC8);
            String formatted = dt.format(FORMATTER);

            LOG.info("[TIMESTAMP_TOOL] Converted timestamp {} -> {}", timestamp, formatted);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("content", List.of(Map.of(
                    "type", "text",
                    "text", formatted)));
            return result;
        } catch (Exception e) {
            throw new XiaoyiUtils.ToolInputError("无效的时间戳，无法转换为日期: " + e.getMessage());
        }
    }
}

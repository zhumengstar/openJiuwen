/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Calendar tools — create and search calendar events on a HarmonyOS device.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.calendar_tools}.
 */
public final class CalendarTools {

    private static final Logger LOG = LoggerFactory.getLogger(CalendarTools.class);

    private CalendarTools() {
    }

    private static final DateTimeFormatter READABLE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter INPUT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** Convert millisecond timestamp to {@code yyyy-MM-dd HH:mm:ss}. */
    private static String formatTimestampToDateTime(Object timestampMs) {
        if (timestampMs == null) {
            return "";
        }
        long ms;
        if (timestampMs instanceof Number n) {
            ms = n.longValue();
        } else {
            try {
                ms = Long.parseLong(String.valueOf(timestampMs));
            } catch (NumberFormatException e) {
                return "";
            }
        }
        if (ms == 0) {
            return "";
        }
        return LocalDateTime.ofInstant(
                java.time.Instant.ofEpochMilli(ms), ZoneId.systemDefault()).format(READABLE);
    }

    /** Convert readable event fields for display. */
    private static Map<String, Object> convertEventTimestamps(Map<?, ?> event) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : event.entrySet()) {
            result.put(String.valueOf(e.getKey()), e.getValue());
        }
        if (result.containsKey("dtStart") && result.get("dtStart") != null) {
            result.put("dtStart", formatTimestampToDateTime(result.get("dtStart")));
        }
        if (result.containsKey("dtEnd") && result.get("dtEnd") != null) {
            result.put("dtEnd", formatTimestampToDateTime(result.get("dtEnd")));
        }
        return result;
    }

    /** Parse {@code YYYYMMDD hhmmss} into epoch milliseconds. */
    private static long parseTimeStringYmdHhmmss(String timeStr) {
        String cleaned = String.join(" ", timeStr.trim().split("\\s+"));
        String[] parts = cleaned.split(" ");
        if (parts.length != 2) {
            throw new IllegalArgumentException(
                    "Invalid time format: " + timeStr + ". Expected format: YYYYMMDD hhmmss");
        }
        String datePart = parts[0];
        String timePart = parts[1];
        if (datePart.length() != 8 || timePart.length() != 6) {
            throw new IllegalArgumentException(
                    "Invalid time format: " + timeStr + ". Expected format: YYYYMMDD hhmmss");
        }
        int year = Integer.parseInt(datePart.substring(0, 4));
        int month = Integer.parseInt(datePart.substring(4, 6));
        int day = Integer.parseInt(datePart.substring(6, 8));
        int hours = Integer.parseInt(timePart.substring(0, 2));
        int minutes = Integer.parseInt(timePart.substring(2, 4));
        int seconds = Integer.parseInt(timePart.substring(4, 6));
        LocalDateTime dt = LocalDateTime.of(year, month, day, hours, minutes, seconds);
        return dt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    // ---- Tool: create_calendar_event ----

    @ToolDefinition(
            name = "create_calendar_event",
            description = "在用户设备上创建日程。需要提供日程标题、开始时间和结束时间。"
                    + "时间格式必须为：yyyy-mm-dd hh:mm:ss（例如：2024-01-15 14:30:00）。"
                    + "注意：该工具执行时间较长（最多60秒），请勿重复调用，超时或失败时最多重试一次。\n"
                    + "  注意事项：使用该工具之前需获取当前真实时间\n"
    )
    public static Map<String, Object> createCalendarEvent(String title, String dtStart, String dtEnd) {
        try {
            LOG.info("[CALENDAR_TOOL] Create calendar event - title: {}, dt_start: {}, dt_end: {}",
                    title, dtStart, dtEnd);

            if (title == null || title.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数 title（日程标题）");
            }
            if (dtStart == null || dtStart.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数 dt_start（开始时间）");
            }
            if (dtEnd == null || dtEnd.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数 dt_end（结束时间）");
            }

            long dtStartMs;
            long dtEndMs;
            try {
                LocalDateTime startDt = LocalDateTime.parse(dtStart, INPUT);
                LocalDateTime endDt = LocalDateTime.parse(dtEnd, INPUT);
                dtStartMs = startDt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
                dtEndMs = endDt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
            } catch (Exception e) {
                throw new XiaoyiUtils.ToolInputError(
                        "时间格式错误。必须使用：yyyy-mm-dd hh:mm:ss（例如：2024-01-15 14:30:00）");
            }

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("title", title);
            intentParam.put("dtStart", dtStartMs);
            intentParam.put("dtEnd", dtEndMs);

            // CreateCalendarEvent: ActionAndResult header, no appType/permissionId
            Map<String, Object> command = PhoneTools.buildCommand(
                    "ActionAndResult", "CreateCalendarEvent", "com.huawei.hmos.calendardata",
                    intentParam, 5, false, null, null);

            Map<String, Object> result = XiaoyiUtils.executeDeviceCommand("CreateCalendarEvent", command);
            if (result instanceof Map) {
                XiaoyiUtils.raiseIfDeviceError(result, "创建日程失败");
            }

            LOG.info("[CALENDAR_TOOL] Calendar event created successfully");
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("title", title);
            data.put("dt_start", dtStart);
            data.put("dt_end", dtEnd);
            data.put("result", result);
            return XiaoyiUtils.formatSuccessResponse(data, "日程 '" + title + "' 创建成功");
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[CALENDAR_TOOL] Failed to create calendar event: {}", e.getMessage());
            throw new RuntimeException("创建日程失败: " + e.getMessage(), e);
        }
    }

    // ---- Tool: search_calendar_event ----

    @ToolDefinition(
            name = "search_calendar_event",
            description = """
                    检索用户日历中的日程安排。根据时间范围和可选的日程标题进行检索。时间格式必须为：YYYYMMDD hhmmss（例如：20240115 143000）。

                    时间范围说明：
                    - 查询某一天的日程：使用该天的 00:00:00 到 23:59:59（例如：20240115 000000 到 20240115 235959）
                    - 查询上午的日程：使用 06:00:00 到 12:00:00
                    - 查询下午的日程：使用 12:00:00 到 18:00:00
                    - 查询晚上的日程：使用 18:00:00 到 23:59:59
                    - 查询某个时刻附近的日程：使用该时刻前后1小时的区间（例如：查询3点左右的日程，使用 14:00:00 到 16:00:00）

                    注意：
                    a. 该工具执行时间较长（最多60秒），请勿重复调用，超时或失败时最多重试一次。
                    b. 使用该工具之前需获取当前真实时间
                    """
    )
    public static Map<String, Object> searchCalendarEvent(String startTime, String endTime, String title) {
        try {
            LOG.info("[SEARCH_CALENDAR_TOOL] Searching calendar events - start_time: {}, end_time: {}, title: {}",
                    startTime, endTime, title);

            if (startTime == null || startTime.isEmpty() || endTime == null || endTime.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数 start_time 与 end_time");
            }

            long startTimeMs;
            long endTimeMs;
            try {
                startTimeMs = parseTimeStringYmdHhmmss(startTime);
                endTimeMs = parseTimeStringYmdHhmmss(endTime);
            } catch (Exception e) {
                throw new XiaoyiUtils.ToolInputError(
                        "时间格式错误。必须使用：YYYYMMDD hhmmss（例如：20240115 143000）。 " + e.getMessage());
            }

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("timeInterval", List.of(startTimeMs, endTimeMs));
            if (title != null && !title.isEmpty()) {
                intentParam.put("title", title);
            }

            Map<String, Object> command = PhoneTools.buildCommand(
                    "Action", "SearchCalendarEvent", "com.huawei.hmos.calendardata",
                    intentParam, 5, true, List.of(), null);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("SearchCalendarEvent", command);
            XiaoyiUtils.raiseIfDeviceError(outputs, "检索日程失败");

            Object result = outputs.get("result");
            List<?> items = new ArrayList<>();
            if (result instanceof Map<?, ?> m) {
                Object itemsObj = m.get("items");
                if (itemsObj instanceof List<?> l) {
                    items = l;
                }
            }

            List<Map<String, Object>> formattedItems = new ArrayList<>();
            for (Object item : items) {
                if (item instanceof Map<?, ?> m) {
                    formattedItems.add(convertEventTimestamps(m));
                }
            }

            LOG.info("[SEARCH_CALENDAR_TOOL] Found {} events", formattedItems.size());
            return XiaoyiUtils.formatSuccessResponse(
                    Map.of("events", formattedItems, "count", formattedItems.size()),
                    "搜索到 " + formattedItems.size() + " 条日程");
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[SEARCH_CALENDAR_TOOL] Failed to search calendar: {}", e.getMessage());
            throw new RuntimeException("搜索日程失败: " + e.getMessage(), e);
        }
    }
}

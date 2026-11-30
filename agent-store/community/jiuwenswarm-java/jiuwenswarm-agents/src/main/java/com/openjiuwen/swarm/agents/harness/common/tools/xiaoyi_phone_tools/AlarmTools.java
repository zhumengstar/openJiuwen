/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Alarm tools — create, search, modify, and delete alarms on a HarmonyOS device.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.alarm_tools}.
 *
 * <p>Intent parameters follow the device-side {@code Intent} convention (camelCase fields).
 */
public final class AlarmTools {

    private static final Logger LOG = LoggerFactory.getLogger(AlarmTools.class);

    private AlarmTools() {
    }

    // ---- Enumerations (mirrors Python frozenset values) ----

    static final Set<Integer> SNOOZE_DURATION = new LinkedHashSet<>(Arrays.asList(5, 10, 15, 20, 25, 30));
    static final Set<Integer> SNOOZE_TOTAL = new LinkedHashSet<>(Arrays.asList(0, 1, 3, 5, 10));
    static final Set<Integer> RING_DURATION = new LinkedHashSet<>(Arrays.asList(1, 5, 10, 15, 20, 30));
    static final Set<Integer> DAYS_OF_WAKE_TYPE = new LinkedHashSet<>(Arrays.asList(0, 1, 2, 3, 4));
    static final List<String> DAYS_OF_WEEK = List.of("Mon", "Tues", "Wed", "Thur", "Fri", "Sat", "Sun");
    static final Set<Integer> ALARM_STATE = new LinkedHashSet<>(Arrays.asList(0, 1));
    static final Set<String> RANGE_TYPE = new LinkedHashSet<>(Arrays.asList("all", "next", "current"));

    // ---- Time helpers ----

    /** Asia/Shanghai wall-clock zone (fallback UTC+8). */
    private static ZoneId alarmDisplayTimezone() {
        try {
            return ZoneId.of("Asia/Shanghai");
        } catch (Exception e) {
            return ZoneOffset.ofHours(8);
        }
    }

    private static boolean isValidAlarmCalendarDate(int month, int day) {
        if (month < 1 || month > 12) {
            return false;
        }
        return day >= 1 && day <= 31;
    }

    private static boolean isValidAlarmClockTime(int hour, int minute, int second) {
        if (hour < 0 || hour > 23) {
            return false;
        }
        if (minute < 0 || minute > 59) {
            return false;
        }
        return second >= 0 && second <= 59;
    }

    /** Parse {@code YYYYMMDD hhmmss} into epoch milliseconds. */
    static Long parseAlarmTimeToMs(String alarmTime) {
        if (alarmTime == null) {
            return null;
        }
        String trimmed = alarmTime.trim();
        if (trimmed.length() < 13) {
            return null;
        }
        String datePart = trimmed.substring(0, 8);
        String timePart = trimmed.substring(8).trim();
        if (datePart.length() != 8 || timePart.length() != 6) {
            return null;
        }
        int year, month, day, hour, minute, second;
        try {
            year = Integer.parseInt(datePart.substring(0, 4));
            month = Integer.parseInt(datePart.substring(4, 6));
            day = Integer.parseInt(datePart.substring(6, 8));
            hour = Integer.parseInt(timePart.substring(0, 2));
            minute = Integer.parseInt(timePart.substring(2, 4));
            second = Integer.parseInt(timePart.substring(4, 6));
        } catch (NumberFormatException e) {
            return null;
        }
        if (!isValidAlarmCalendarDate(month, day)) {
            return null;
        }
        if (!isValidAlarmClockTime(hour, minute, second)) {
            return null;
        }
        try {
            LocalDateTime ldt = LocalDateTime.of(year, month, day, hour, minute, second);
            ZonedDateTime zdt = ldt.atZone(alarmDisplayTimezone());
            return zdt.toInstant().toEpochMilli();
        } catch (Exception e) {
            return null;
        }
    }

    /** Next occurrence of {@code hour:minute} in the wall-clock zone, epoch milliseconds. */
    static long alarmTimeMsFromHourMinute(int hour, int minute) {
        ZoneId tz = alarmDisplayTimezone();
        ZonedDateTime now = ZonedDateTime.now(tz);
        ZonedDateTime target = now.withHour(hour).withMinute(minute).withSecond(0).withNano(0);
        if (!target.isAfter(now)) {
            target = target.plusDays(1);
        }
        return target.toInstant().toEpochMilli();
    }

    @SuppressWarnings("unchecked")
    private static List<String> normalizeDaysOfWeek(Object raw) {
        if (raw == null) {
            return new ArrayList<>();
        }
        List<Object> days;
        if (raw instanceof String s) {
            try {
                Object parsed = Json.parseMap(s);
                if (!(parsed instanceof List<?> l)) {
                    throw new XiaoyiUtils.ToolInputError("days_of_week JSON 须为数组");
                }
                days = (List<Object>) (List<?>) l;
            } catch (XiaoyiUtils.ToolInputError e) {
                throw e;
            } catch (Exception e) {
                throw new XiaoyiUtils.ToolInputError("days_of_week 不是合法 JSON 数组字符串: " + e.getMessage());
            }
        } else if (raw instanceof List<?> l) {
            days = (List<Object>) (List<?>) l;
        } else {
            throw new XiaoyiUtils.ToolInputError("days_of_week 须为数组或 JSON 字符串");
        }
        List<String> out = new ArrayList<>();
        for (Object d : days) {
            String ds = String.valueOf(d);
            if (!DAYS_OF_WEEK.contains(ds)) {
                throw new XiaoyiUtils.ToolInputError(
                        "days_of_week 元素须为: " + String.join(", ", DAYS_OF_WEEK) + "，当前: " + ds);
            }
            out.add(ds);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, String>> normalizeDeleteItems(Object items, String alarmId) {
        if (items == null && alarmId != null) {
            return List.of(Map.of("entityId", String.valueOf(alarmId)));
        }
        if (items == null) {
            throw new XiaoyiUtils.ToolInputError("须提供 items（列表或 JSON 字符串）或 alarm_id（单个删除）");
        }
        List<?> parsedList;
        if (items instanceof String s) {
            try {
                Object parsed = Json.parseMap(s);
                if (!(parsed instanceof List<?> l)) {
                    throw new XiaoyiUtils.ToolInputError("items JSON 须为数组");
                }
                parsedList = l;
            } catch (XiaoyiUtils.ToolInputError e) {
                throw e;
            } catch (Exception e) {
                throw new XiaoyiUtils.ToolInputError("items 不是合法 JSON 数组: " + e.getMessage());
            }
        } else if (items instanceof List<?> l) {
            parsedList = l;
        } else {
            throw new XiaoyiUtils.ToolInputError("items 须为列表或 JSON 数组字符串");
        }
        if (parsedList.isEmpty()) {
            throw new XiaoyiUtils.ToolInputError("items 不能为空");
        }
        List<Map<String, String>> result = new ArrayList<>();
        for (int i = 0; i < parsedList.size(); i++) {
            Object item = parsedList.get(i);
            if (!(item instanceof Map<?, ?> m)) {
                throw new XiaoyiUtils.ToolInputError("items[" + i + "] 须为对象");
            }
            Object eid = m.get("entityId");
            if (eid == null || eid.toString().isEmpty()) {
                eid = m.get("entity_id");
            }
            if (eid == null || eid.toString().isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("items[" + i + "] 缺少有效 entityId/entity_id");
            }
            result.add(Map.of("entityId", String.valueOf(eid)));
        }
        return result;
    }

    // ---- Tool: create_alarm ----

    @ToolDefinition(
            name = "create_alarm",
            description = """
                    在用户设备上创建闹钟。

                    时间（二选一，优先 alarm_time）：
                    - alarm_time: 字符串 YYYYMMDD hhmmss（例如 20240315 143000）
                    - hour + minute: 仅时分时使用，将取「下一次」该时刻（本地时间）

                    可选：
                    - alarm_title / label: 标题，默认「闹钟」（label 为 alarm_title 的别名）
                    - alarm_snooze_duration: 小睡间隔（分钟），5/10/15/20/25/30，默认 10
                    - alarm_snooze_total: 再响次数，0/1/3/5/10，默认 0
                    - alarm_ring_duration: 响铃时长（分钟），1/5/10/15/20/30，默认 5
                    - days_of_wake_type: 0 单次 1 法定节假日 2 每天 3 自定义 4 法定工作日，默认 0
                    - days_of_week: 仅当 days_of_wake_type=3 时必填；JSON 字符串或单元素列表，值 Mon..Sun

                    注意：操作约 60 秒超时；失败最多重试一次；创建前宜确认当前真实日期时间。
                    """
    )
    public static Map<String, Object> createAlarm(
            Integer hour, Integer minute, String alarmTime,
            String alarmTitle, String label,
            Integer alarmSnoozeDuration, Integer alarmSnoozeTotal,
            Integer alarmRingDuration, Integer daysOfWakeType,
            Object daysOfWeek) {
        try {
            String title = alarmTitle != null ? alarmTitle : label;
            if (title == null || title.isEmpty()) {
                title = "闹钟";
            }

            int snoozeD = alarmSnoozeDuration != null ? alarmSnoozeDuration : 10;
            int snoozeT = alarmSnoozeTotal != null ? alarmSnoozeTotal : 0;
            int ringD = alarmRingDuration != null ? alarmRingDuration : 5;
            int wakeT = daysOfWakeType != null ? daysOfWakeType : 0;

            if (!SNOOZE_DURATION.contains(snoozeD)) {
                throw new XiaoyiUtils.ToolInputError("alarm_snooze_duration 须为: " + sortedInts(SNOOZE_DURATION));
            }
            if (!SNOOZE_TOTAL.contains(snoozeT)) {
                throw new XiaoyiUtils.ToolInputError("alarm_snooze_total 须为: " + sortedInts(SNOOZE_TOTAL));
            }
            if (!RING_DURATION.contains(ringD)) {
                throw new XiaoyiUtils.ToolInputError("alarm_ring_duration 须为: " + sortedInts(RING_DURATION));
            }
            if (!DAYS_OF_WAKE_TYPE.contains(wakeT)) {
                throw new XiaoyiUtils.ToolInputError("days_of_wake_type 须为: " + sortedInts(DAYS_OF_WAKE_TYPE));
            }

            Long alarmMs;
            if (alarmTime != null && !alarmTime.isEmpty()) {
                alarmMs = parseAlarmTimeToMs(alarmTime);
                if (alarmMs == null) {
                    throw new XiaoyiUtils.ToolInputError(
                            "alarm_time 格式须为 YYYYMMDD hhmmss（例如 20240315 143000）");
                }
            } else if (hour != null && minute != null) {
                if (hour < 0 || hour > 23) {
                    throw new XiaoyiUtils.ToolInputError("hour 须为 0-23 的整数");
                }
                if (minute < 0 || minute > 59) {
                    throw new XiaoyiUtils.ToolInputError("minute 须为 0-59 的整数");
                }
                alarmMs = alarmTimeMsFromHourMinute(hour, minute);
            } else {
                throw new XiaoyiUtils.ToolInputError(
                        "请提供 alarm_time（YYYYMMDD hhmmss）或同时提供 hour 与 minute");
            }

            List<String> weekList = new ArrayList<>();
            if (wakeT == 3) {
                weekList = normalizeDaysOfWeek(daysOfWeek);
            } else if (daysOfWeek != null) {
                LOG.warn("[ALARM_TOOL] 已忽略 days_of_week（仅当 days_of_wake_type=3 时有效），"
                        + "当前 days_of_wake_type={}", wakeT);
            }

            Map<String, Object> intentParam = new LinkedHashMapBuilder()
                    .put("entityName", "Alarm")
                    .put("alarmTime", alarmMs)
                    .put("alarmTitle", title)
                    .put("alarmSnoozeDuration", snoozeD)
                    .put("alarmSnoozeTotal", snoozeT)
                    .put("alarmRingDuration", ringD)
                    .put("daysOfWakeType", wakeT)
                    .build();
            if (wakeT == 3 && !weekList.isEmpty()) {
                intentParam.put("daysOfWeek", weekList);
            }

            LOG.info("[ALARM_TOOL] Creating alarm, alarmTime(ms)={}", alarmMs);

            Map<String, Object> command = PhoneTools.buildCommand(
                    "Action", "CreateAlarm", "com.huawei.hmos.clock",
                    intentParam, 5, false, List.of(), null);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("CreateAlarm", command);
            XiaoyiUtils.raiseIfDeviceError(outputs, "创建闹钟失败");

            Object result = outputs.get("result");
            Map<String, Object> resultMap = result instanceof Map<?, ?> m
                    ? castStringMap(m) : new java.util.LinkedHashMap<>();

            LOG.info("[ALARM_TOOL] Alarm created successfully");
            return XiaoyiUtils.formatSuccessResponse(
                    Map.of(
                            "success", true,
                            "alarm", extractAlarmFields(resultMap),
                            "code", outputs.get("code") != null ? outputs.get("code") : ""),
                    "闹钟创建成功");
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[ALARM_TOOL] Failed to create alarm: {}", e.getMessage());
            throw new RuntimeException("创建闹钟失败: " + e.getMessage(), e);
        }
    }

    // ---- Tool: search_alarms ----

    @ToolDefinition(
            name = "search_alarms",
            description = """
                    检索用户设备上的闹钟。至少满足一种检索条件（默认查询全部）。

                    条件（可组合）：
                    - range_type: all / next / current
                    - alarm_state: 0 关闭 1 开启
                    - days_of_wake_type: 0-4（与创建时含义相同）
                    - start_time + end_time: 时间区间，格式均为 YYYYMMDD hhmmss，须成对出现；
                      设备侧为 timeInterval: [startMs, endMs]

                    注意：操作约 60 秒超时；检索前宜确认当前时间。
                    """
    )
    public static Map<String, Object> searchAlarms(
            String rangeType, Integer alarmState, Integer daysOfWakeType,
            String startTime, String endTime) {
        try {
            boolean hasRange = rangeType != null;
            boolean hasAs = alarmState != null;
            boolean hasWake = daysOfWakeType != null;
            boolean hasStart = startTime != null;
            boolean hasEnd = endTime != null;

            if (hasStart != hasEnd) {
                throw new XiaoyiUtils.ToolInputError("start_time 与 end_time 须同时提供或同时省略");
            }
            if (!(hasRange || hasAs || hasWake || (hasStart && hasEnd))) {
                rangeType = "all";
            }

            Map<String, Object> intentParam = new LinkedHashMapBuilder().build();
            if (rangeType != null) {
                if (!RANGE_TYPE.contains(rangeType)) {
                    throw new XiaoyiUtils.ToolInputError("range_type 须为: " + sortedStrings(RANGE_TYPE));
                }
                intentParam.put("rangeType", rangeType);
            }
            if (alarmState != null) {
                if (!ALARM_STATE.contains(alarmState)) {
                    throw new XiaoyiUtils.ToolInputError("alarm_state 须为 0 或 1");
                }
                intentParam.put("alarmState", alarmState);
            }
            if (daysOfWakeType != null) {
                if (!DAYS_OF_WAKE_TYPE.contains(daysOfWakeType)) {
                    throw new XiaoyiUtils.ToolInputError(
                            "days_of_wake_type 须为: " + sortedInts(DAYS_OF_WAKE_TYPE));
                }
                intentParam.put("daysOfWakeType", daysOfWakeType);
            }
            if (hasStart && hasEnd) {
                Long sm = parseAlarmTimeToMs(startTime != null ? startTime : "");
                Long em = parseAlarmTimeToMs(endTime != null ? endTime : "");
                if (sm == null) {
                    throw new XiaoyiUtils.ToolInputError("start_time 格式须为 YYYYMMDD hhmmss");
                }
                if (em == null) {
                    throw new XiaoyiUtils.ToolInputError("end_time 格式须为 YYYYMMDD hhmmss");
                }
                if (sm >= em) {
                    throw new XiaoyiUtils.ToolInputError("start_time 须早于 end_time");
                }
                intentParam.put("timeInterval", List.of(sm, em));
            }

            LOG.info("[ALARM_TOOL] Searching alarms, intent keys={}", intentParam.keySet());

            Map<String, Object> command = PhoneTools.buildCommand(
                    "Action", "SearchAlarm", "com.huawei.hmos.clock",
                    intentParam, 5, false, List.of(), null);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("SearchAlarm", command);
            XiaoyiUtils.raiseIfDeviceError(outputs, "检索闹钟失败");

            Object result = outputs.get("result");
            List<Object> items = new ArrayList<>();
            if (result instanceof Map<?, ?> m) {
                Object itemsObj = m.get("items");
                if (itemsObj instanceof List<?> l) {
                    items.addAll(l);
                }
            }

            List<Object> parsedAlarms = new ArrayList<>();
            for (Object item : items) {
                if (item instanceof String s) {
                    try {
                        parsedAlarms.add(Json.parseMap(s));
                    } catch (Exception e) {
                        LOG.warn("[ALARM_TOOL] 无法解析闹钟项: {}, error: {}", s, e.getMessage());
                    }
                } else {
                    parsedAlarms.add(item);
                }
            }

            LOG.info("[ALARM_TOOL] Found {} alarms", parsedAlarms.size());
            return XiaoyiUtils.formatSuccessResponse(
                    Map.of("alarms", parsedAlarms, "count", parsedAlarms.size()),
                    "找到 " + parsedAlarms.size() + " 个闹钟");
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[ALARM_TOOL] Failed to search alarms: {}", e.getMessage());
            throw new RuntimeException("搜索闹钟失败: " + e.getMessage(), e);
        }
    }

    // ---- Tool: modify_alarm ----

    @ToolDefinition(
            name = "modify_alarm",
            description = """
                    修改用户设备上已有闹钟。须提供 entity_id（设备返回的 entityId）。

                    可选字段（与创建一致，仅填需要修改的项）：
                    - alarm_time: YYYYMMDD hhmmss
                    - alarm_title: 标题
                    - alarm_state: 0 关 1 开
                    - alarm_snooze_duration / alarm_snooze_total / alarm_ring_duration: 枚举同创建
                    - days_of_wake_type / days_of_week: 自定义星期规则同创建

                    兼容：alarm_id 与 entity_id 二选一（同为设备侧闹钟实体 ID）。
                    enabled: true/false 与 alarm_state 二选一（enabled 映射为 1/0）。

                    注意：修改未涉及的字段时，若希望保持原值，宜先 search_alarms 取原值再一并传入，避免默认覆盖。
                    """
    )
    public static Map<String, Object> modifyAlarm(
            String entityId, String alarmId, String alarmTime,
            String alarmTitle, Integer alarmState, Boolean enabled,
            Integer alarmSnoozeDuration, Integer alarmSnoozeTotal,
            Integer alarmRingDuration, Integer daysOfWakeType,
            Object daysOfWeek) {
        try {
            String eid = (entityId != null ? entityId : (alarmId != null ? alarmId : "")).trim();
            if (eid.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少 entity_id 或 alarm_id（设备侧闹钟 entityId）");
            }

            Map<String, Object> intentParam = new LinkedHashMapBuilder()
                    .put("entityName", "Alarm")
                    .put("entityId", eid)
                    .build();

            if (alarmTime != null) {
                Long ms = parseAlarmTimeToMs(alarmTime);
                if (ms == null) {
                    throw new XiaoyiUtils.ToolInputError("alarm_time 格式须为 YYYYMMDD hhmmss");
                }
                intentParam.put("alarmTime", ms);
            }
            if (alarmTitle != null) {
                intentParam.put("alarmTitle", alarmTitle);
            }
            Integer effState = alarmState;
            if (effState == null && enabled != null) {
                effState = enabled ? 1 : 0;
            }
            if (effState != null) {
                if (!ALARM_STATE.contains(effState)) {
                    throw new XiaoyiUtils.ToolInputError("alarm_state 须为 0 或 1");
                }
                intentParam.put("alarmState", effState);
            }
            if (alarmSnoozeDuration != null) {
                if (!SNOOZE_DURATION.contains(alarmSnoozeDuration)) {
                    throw new XiaoyiUtils.ToolInputError(
                            "alarm_snooze_duration 须为: " + sortedInts(SNOOZE_DURATION));
                }
                intentParam.put("alarmSnoozeDuration", alarmSnoozeDuration);
            }
            if (alarmSnoozeTotal != null) {
                if (!SNOOZE_TOTAL.contains(alarmSnoozeTotal)) {
                    throw new XiaoyiUtils.ToolInputError(
                            "alarm_snooze_total 须为: " + sortedInts(SNOOZE_TOTAL));
                }
                intentParam.put("alarmSnoozeTotal", alarmSnoozeTotal);
            }
            if (alarmRingDuration != null) {
                if (!RING_DURATION.contains(alarmRingDuration)) {
                    throw new XiaoyiUtils.ToolInputError(
                            "alarm_ring_duration 须为: " + sortedInts(RING_DURATION));
                }
                intentParam.put("alarmRingDuration", alarmRingDuration);
            }
            if (daysOfWakeType != null) {
                if (!DAYS_OF_WAKE_TYPE.contains(daysOfWakeType)) {
                    throw new XiaoyiUtils.ToolInputError(
                            "days_of_wake_type 须为: " + sortedInts(DAYS_OF_WAKE_TYPE));
                }
                intentParam.put("daysOfWakeType", daysOfWakeType);
            }
            if (daysOfWeek != null) {
                if (daysOfWakeType == null || daysOfWakeType != 3) {
                    if (daysOfWakeType == null) {
                        throw new XiaoyiUtils.ToolInputError(
                                "使用 days_of_week 时请同时指定 days_of_wake_type=3");
                    }
                    LOG.warn("[ALARM_TOOL] 已忽略 days_of_week（仅当 days_of_wake_type=3 时有效）");
                } else {
                    List<String> weekList = normalizeDaysOfWeek(daysOfWeek);
                    if (!weekList.isEmpty()) {
                        intentParam.put("daysOfWeek", weekList);
                    }
                }
            }

            LOG.info("[ALARM_TOOL] Modifying alarm entityId={}", eid);

            Map<String, Object> command = PhoneTools.buildCommand(
                    "Action", "ModifyAlarm", "com.huawei.hmos.clock",
                    intentParam, 5, false, List.of(), null);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("ModifyAlarm", command);
            XiaoyiUtils.raiseIfDeviceError(outputs, "修改闹钟失败");

            Object result = outputs.get("result");
            Map<String, Object> resultMap = result instanceof Map<?, ?> m
                    ? castStringMap(m) : new java.util.LinkedHashMap<>();

            return XiaoyiUtils.formatSuccessResponse(
                    extractAlarmFieldsWithId(resultMap, eid),
                    "闹钟修改成功");
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[ALARM_TOOL] Failed to modify alarm: {}", e.getMessage());
            throw new RuntimeException("修改闹钟失败: " + e.getMessage(), e);
        }
    }

    // ---- Tool: delete_alarm ----

    @ToolDefinition(
            name = "delete_alarm",
            description = """
                    删除用户设备上的闹钟。

                    参数（二选一）：
                    - items: 待删列表，每项含 entityId（或 entity_id）；可为 JSON 数组字符串
                    - alarm_id: 仅删一个时可直接传实体 ID

                    注意：删除不可恢复；操作约 60 秒超时。
                    """
    )
    public static Map<String, Object> deleteAlarm(Object items, String alarmId) {
        try {
            List<Map<String, String>> normItems = normalizeDeleteItems(items, alarmId);
            LOG.info("[ALARM_TOOL] Deleting {} alarm(s)", normItems.size());

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("items", normItems);

            Map<String, Object> command = PhoneTools.buildCommand(
                    "Action", "DeleteAlarm", "com.huawei.hmos.clock",
                    intentParam, 5, false, List.of(), null);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("DeleteAlarm", command);
            XiaoyiUtils.raiseIfDeviceError(outputs, "删除闹钟失败");

            Object result = outputs.get("result");
            Map<String, Object> resultMap = result instanceof Map<?, ?> m
                    ? castStringMap(m) : new java.util.LinkedHashMap<>();

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("items", normItems);
            data.put("entityId", resultMap.getOrDefault("entityId", ""));
            data.put("success", true);
            return XiaoyiUtils.formatSuccessResponse(data, "闹钟已删除");
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[ALARM_TOOL] Failed to delete alarm: {}", e.getMessage());
            throw new RuntimeException("删除闹钟失败: " + e.getMessage(), e);
        }
    }

    // ---- Helpers ----

    private static Map<String, Object> extractAlarmFields(Map<String, Object> result) {
        Map<String, Object> alarm = new LinkedHashMap<>();
        alarm.put("entityId", result.getOrDefault("entityId", ""));
        alarm.put("entityName", result.getOrDefault("entityName", ""));
        alarm.put("alarmTitle", result.getOrDefault("alarmTitle", ""));
        alarm.put("alarmTime", result.getOrDefault("alarmTime", ""));
        alarm.put("alarmState", result.getOrDefault("alarmState", ""));
        alarm.put("alarmRingDuration", result.getOrDefault("alarmRingDuration", ""));
        alarm.put("alarmSnoozeDuration", result.getOrDefault("alarmSnoozeDuration", ""));
        alarm.put("alarmSnoozeTotal", result.getOrDefault("alarmSnoozeTotal", ""));
        alarm.put("daysOfWakeType", result.getOrDefault("daysOfWakeType", ""));
        return alarm;
    }

    private static Map<String, Object> extractAlarmFieldsWithId(Map<String, Object> result, String eid) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("entity_id", eid);
        data.put("entityId", result.getOrDefault("entityId", ""));
        data.put("alarmTitle", result.getOrDefault("alarmTitle", ""));
        data.put("alarmTime", result.getOrDefault("alarmTime", ""));
        data.put("alarmState", result.getOrDefault("alarmState", ""));
        data.put("alarmRingDuration", result.getOrDefault("alarmRingDuration", ""));
        data.put("alarmSnoozeDuration", result.getOrDefault("alarmSnoozeDuration", ""));
        data.put("alarmSnoozeTotal", result.getOrDefault("alarmSnoozeTotal", ""));
        data.put("daysOfWakeType", result.getOrDefault("daysOfWakeType", ""));
        return data;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castStringMap(Map<?, ?> m) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }

    private static String sortedInts(Set<Integer> set) {
        return set.stream().sorted().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining(", ", "[", "]"));
    }

    private static String sortedStrings(Set<String> set) {
        return set.stream().sorted()
                .collect(java.util.stream.Collectors.joining(", ", "[", "]"));
    }

    /** Tiny builder to keep intentParam construction readable. */
    private static final class LinkedHashMapBuilder {
        private final Map<String, Object> map = new java.util.LinkedHashMap<>();

        LinkedHashMapBuilder put(String key, Object value) {
            map.put(key, value);
            return this;
        }

        Map<String, Object> build() {
            return map;
        }
    }
}

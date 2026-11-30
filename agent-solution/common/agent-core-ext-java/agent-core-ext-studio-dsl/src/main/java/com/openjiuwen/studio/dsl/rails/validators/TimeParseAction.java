/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.rails.validators;

import com.openjiuwen.studio.dsl.rails.ActionConfig;
import com.openjiuwen.studio.dsl.rails.FormatAction;
import com.openjiuwen.studio.dsl.rails.formatters.DateTimeFormatValidateAction;
import com.openjiuwen.studio.dsl.rails.ValidateAction;

import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * parse_time — aligned with Python {@code TimeParseAction} (parse_time_validator.py).
 *
 * <p>H17: 上午/下午/晚上/凌晨, N分/时/秒后, 今天/明天/…, N天前/后, 下周X/下下周X; clock base
 * {@code Asia/Shanghai}; unparsed values returned unchanged.
 *
 * @since 2026-08-25
 */
public final class TimeParseAction extends FormatAction {
    /** Oracle uses {@code datetime.now(utc)+8h}; fixed Asia/Shanghai. */
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final List<String> DATE_TRIGGER_WORDS = List.of("年", "月", "日", "号", "天", "周");
    private static final List<String> TIME_TRIGGER_WORDS = List.of("点", "刻", "分", "时");

    private static final Pattern REL_MINUTES = Pattern.compile("(\\d+)\\s*分钟\\s*(?:后|以后)");
    private static final Pattern REL_HOURS = Pattern.compile("(\\d+)\\s*小时\\s*(?:后|以后)");
    private static final Pattern REL_SECONDS = Pattern.compile("(\\d+)\\s*秒\\s*(?:后|以后)");

    private static final Pattern DAY_TODAY = Pattern.compile("今天");
    private static final Pattern DAY_TOMORROW = Pattern.compile("明天");
    private static final Pattern DAY_DAY_AFTER = Pattern.compile("后天");
    private static final Pattern DAY_THREE_AHEAD = Pattern.compile("大后天");
    private static final Pattern DAY_YESTERDAY = Pattern.compile("昨天");
    private static final Pattern DAY_DAY_BEFORE = Pattern.compile("前天");
    private static final Pattern DAY_THREE_AGO = Pattern.compile("大前天");
    private static final Pattern DAYS_LATER = Pattern.compile("(\\d+)\\s*天\\s*(?:后|以后)");
    private static final Pattern DAYS_AGO = Pattern.compile("(\\d+)\\s*天\\s*(?:前|以前)");

    private static final Pattern WEEKDAY = Pattern.compile("(下下周|下周)([一二三四五六日天])");

    private static final Pattern AM = Pattern.compile("上午\\s*(\\d{1,2})[:：]?(\\d{1,2})?");
    private static final Pattern PM = Pattern.compile("下午\\s*(\\d{1,2})[:：]?(\\d{1,2})?");
    private static final Pattern EVENING = Pattern.compile("晚上\\s*(\\d{1,2})[:：]?(\\d{1,2})?");
    private static final Pattern DAWN = Pattern.compile("凌晨\\s*(\\d{1,2})[:：]?(\\d{1,2})?");
    private static final Pattern HH_MM = Pattern.compile("(\\d{1,2})[:：](\\d{1,2})");
    private static final Pattern HOUR_POINT = Pattern.compile("(\\d{1,2})点");

    private static final Pattern YMD_HM =
            Pattern.compile(
                    "(\\d{4})[年/\\-](\\d{1,2})[月/\\-](\\d{1,2})[日号]?\\s*(\\d{1,2})[:：](\\d{1,2})");
    private static final Pattern YMD =
            Pattern.compile("(\\d{4})[年/\\-](\\d{1,2})[月/\\-](\\d{1,2})[日号]?");
    private static final Pattern MD = Pattern.compile("(\\d{1,2})[月/\\-](\\d{1,2})[日号]?");

    private static final Map<String, Integer> WEEKDAY_CN =
            Map.of(
                    "一", 0,
                    "二", 1,
                    "三", 2,
                    "四", 3,
                    "五", 4,
                    "六", 5,
                    "日", 6,
                    "天", 6);

    /**
     * TimeParseAction.
     *
     * @param config config
     */
    public TimeParseAction(ActionConfig config) {
        super(config);
    }

    @Override
    public Map<String, Object> execute(Map<String, Object> context) {
        String format = String.valueOf(extraArgs.getOrDefault("format", "%Y-%m-%d %H:%M"));
        String javaFmt = DateTimeFormatValidateAction.toJavaPattern(format);
        Map<String, Object> args = ValidateAction.argsOf(context);
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : args.entrySet()) {
            out.put(e.getKey(), formatValue(e.getValue(), javaFmt));
        }
        return wrapArgs(out);
    }

    @Override
    protected Object formatField(String fieldName, Object value) {
        String format = String.valueOf(extraArgs.getOrDefault("format", "%Y-%m-%d %H:%M"));
        return formatValue(value, DateTimeFormatValidateAction.toJavaPattern(format));
    }

    private static Object formatValue(Object value, String javaFmt) {
        if (!(value instanceof String s) || s.isBlank()) {
            return value;
        }
        Optional<String> parsed = parseTime(s.trim(), javaFmt);
        if (parsed.isPresent()) {
            return parsed.get();
        }
        return value;
    }

    /**
     * Parse natural-language time; empty means keep original value.
     *
     * @param timeStr input
     * @param javaFmt Java DateTimeFormatter pattern
     * @return formatted optional
     */
    public static Optional<String> parseTime(String timeStr, String javaFmt) {
        boolean hasDate = containsAny(timeStr, DATE_TRIGGER_WORDS);
        boolean hasTime = containsAny(timeStr, TIME_TRIGGER_WORDS);
        if (!hasDate && !hasTime) {
            return Optional.empty();
        }
        try {
            if (hasTime && !hasDate) {
                return parseTimeOnly(timeStr, javaFmt);
            }
            if (hasDate) {
                return parseDateTime(timeStr, javaFmt);
            }
            return Optional.empty();
        } catch (DateTimeException | IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    private static Optional<String> parseTimeOnly(String timeStr, String javaFmt) {
        LocalDateTime now = nowShanghai();
        Optional<String> relative = parseRelativeTime(timeStr, now, javaFmt);
        if (relative.isPresent()) {
            return relative;
        }
        Matcher m = AM.matcher(timeStr);
        if (m.find()) {
            return Optional.of(formatClock(now, intGroup(m, 1), intGroupOr(m, 2, 0), javaFmt, false));
        }
        m = PM.matcher(timeStr);
        if (m.find()) {
            return Optional.of(formatClock(now, intGroup(m, 1), intGroupOr(m, 2, 0), javaFmt, true));
        }
        m = EVENING.matcher(timeStr);
        if (m.find()) {
            return Optional.of(formatClock(now, intGroup(m, 1), intGroupOr(m, 2, 0), javaFmt, true));
        }
        m = DAWN.matcher(timeStr);
        if (m.find()) {
            return Optional.of(formatClock(now, intGroup(m, 1), intGroupOr(m, 2, 0), javaFmt, false));
        }
        m = HH_MM.matcher(timeStr);
        if (m.find()) {
            return Optional.of(formatClock(now, intGroup(m, 1), intGroup(m, 2), javaFmt, false));
        }
        m = HOUR_POINT.matcher(timeStr);
        if (m.find()) {
            return Optional.of(formatClock(now, intGroup(m, 1), 0, javaFmt, false));
        }
        return Optional.empty();
    }

    private static Optional<String> parseDateTime(String timeStr, String javaFmt) {
        LocalDateTime now = nowShanghai();
        Optional<String> relative = parseRelativeDate(timeStr, now, javaFmt);
        if (relative.isPresent()) {
            return relative;
        }
        Matcher m = YMD_HM.matcher(timeStr);
        if (m.find()) {
            int hour = applyPmIfNeeded(timeStr, Integer.parseInt(m.group(4)));
            return Optional.of(
                    LocalDateTime.of(
                                    Integer.parseInt(m.group(1)),
                                    Integer.parseInt(m.group(2)),
                                    Integer.parseInt(m.group(3)),
                                    hour,
                                    Integer.parseInt(m.group(5)))
                            .format(DateTimeFormatter.ofPattern(javaFmt)));
        }
        m = YMD.matcher(timeStr);
        if (m.find()) {
            LocalDateTime base =
                    LocalDateTime.of(
                            Integer.parseInt(m.group(1)),
                            Integer.parseInt(m.group(2)),
                            Integer.parseInt(m.group(3)),
                            0,
                            0);
            return Optional.of(applyClockFromText(timeStr, base, javaFmt));
        }
        m = MD.matcher(timeStr);
        if (m.find()) {
            LocalDateTime base =
                    LocalDateTime.of(now.getYear(), Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), 0, 0);
            return Optional.of(applyClockFromText(timeStr, base, javaFmt));
        }
        LocalDateTime fallback = DateTimeFormatValidateAction.tryParse(timeStr);
        if (fallback != null) {
            return Optional.of(fallback.format(DateTimeFormatter.ofPattern(javaFmt)));
        }
        return Optional.empty();
    }

    private static Optional<String> parseRelativeTime(String timeStr, LocalDateTime base, String javaFmt) {
        Matcher m = REL_MINUTES.matcher(timeStr);
        if (m.find()) {
            return Optional.of(
                    base.plusMinutes(Long.parseLong(m.group(1))).format(DateTimeFormatter.ofPattern(javaFmt)));
        }
        m = REL_HOURS.matcher(timeStr);
        if (m.find()) {
            return Optional.of(
                    base.plusHours(Long.parseLong(m.group(1))).format(DateTimeFormatter.ofPattern(javaFmt)));
        }
        m = REL_SECONDS.matcher(timeStr);
        if (m.find()) {
            return Optional.of(
                    base.plusSeconds(Long.parseLong(m.group(1))).format(DateTimeFormatter.ofPattern(javaFmt)));
        }
        return Optional.empty();
    }

    private static Optional<String> parseRelativeDate(String timeStr, LocalDateTime base, String javaFmt) {
        Optional<LocalDateTime> named = matchNamedRelativeDay(timeStr, base);
        LocalDateTime dt = named.orElse(null);
        if (dt == null) {
            Matcher later = DAYS_LATER.matcher(timeStr);
            if (later.find()) {
                dt = base.plusDays(Long.parseLong(later.group(1)));
            } else {
                Matcher ago = DAYS_AGO.matcher(timeStr);
                if (ago.find()) {
                    dt = base.minusDays(Long.parseLong(ago.group(1)));
                }
            }
        }
        if (dt != null) {
            return Optional.of(applyClockFromText(timeStr, dt, javaFmt));
        }
        Matcher week = WEEKDAY.matcher(timeStr);
        if (week.find()) {
            Integer target = WEEKDAY_CN.get(week.group(2));
            if (target != null) {
                int pythonWeekday = base.getDayOfWeek().getValue() - 1;
                int daysAhead = (target - pythonWeekday + 7) % 7;
                if (daysAhead == 0) {
                    daysAhead = 7;
                }
                if ("下下周".equals(week.group(1))) {
                    daysAhead += 7;
                }
                return Optional.of(applyClockFromText(timeStr, base.plusDays(daysAhead), javaFmt));
            }
        }
        return Optional.empty();
    }

    private static Optional<LocalDateTime> matchNamedRelativeDay(String timeStr, LocalDateTime base) {
        if (DAY_TODAY.matcher(timeStr).find()) {
            return Optional.of(base);
        }
        if (DAY_TOMORROW.matcher(timeStr).find()) {
            return Optional.of(base.plusDays(1));
        }
        if (DAY_DAY_AFTER.matcher(timeStr).find()) {
            return Optional.of(base.plusDays(2));
        }
        if (DAY_THREE_AHEAD.matcher(timeStr).find()) {
            return Optional.of(base.plusDays(3));
        }
        if (DAY_YESTERDAY.matcher(timeStr).find()) {
            return Optional.of(base.minusDays(1));
        }
        if (DAY_DAY_BEFORE.matcher(timeStr).find()) {
            return Optional.of(base.minusDays(2));
        }
        if (DAY_THREE_AGO.matcher(timeStr).find()) {
            return Optional.of(base.minusDays(3));
        }
        return Optional.empty();
    }

    private static String applyClockFromText(String timeStr, LocalDateTime dt, String javaFmt) {
        Optional<Matcher> periodOpt = firstPeriodClock(timeStr);
        if (periodOpt.isPresent()) {
            Matcher period = periodOpt.get();
            int hour = Integer.parseInt(period.group(1));
            int minute =
                    period.groupCount() >= 2 && period.group(2) != null && !period.group(2).isEmpty()
                            ? Integer.parseInt(period.group(2))
                            : 0;
            hour = applyPmIfNeeded(timeStr, hour);
            return dt.withHour(hour).withMinute(minute).withSecond(0).withNano(0)
                    .format(DateTimeFormatter.ofPattern(javaFmt));
        }
        if (hasExplicitClockHint(timeStr)) {
            Matcher timeMatch = HH_MM.matcher(timeStr);
            if (timeMatch.find()) {
                int hour = applyPmIfNeeded(timeStr, Integer.parseInt(timeMatch.group(1)));
                int minute = Integer.parseInt(timeMatch.group(2));
                return dt.withHour(hour).withMinute(minute).withSecond(0).withNano(0)
                        .format(DateTimeFormatter.ofPattern(javaFmt));
            }
            Matcher hourOnly = HOUR_POINT.matcher(timeStr);
            if (hourOnly.find()) {
                int hour = applyPmIfNeeded(timeStr, Integer.parseInt(hourOnly.group(1)));
                return dt.withHour(hour).withMinute(0).withSecond(0).withNano(0)
                        .format(DateTimeFormatter.ofPattern(javaFmt));
            }
        }
        // No clock in text: keep base time-of-day (Python relative-date behavior).
        return dt.format(DateTimeFormatter.ofPattern(javaFmt));
    }

    private static boolean hasExplicitClockHint(String timeStr) {
        return timeStr.contains(":")
                || timeStr.contains("：")
                || timeStr.contains("点")
                || timeStr.contains("时")
                || timeStr.contains("上午")
                || timeStr.contains("下午")
                || timeStr.contains("晚上")
                || timeStr.contains("凌晨");
    }

    private static Optional<Matcher> firstPeriodClock(String timeStr) {
        Matcher m = PM.matcher(timeStr);
        if (m.find()) {
            return Optional.of(m);
        }
        m = EVENING.matcher(timeStr);
        if (m.find()) {
            return Optional.of(m);
        }
        m = AM.matcher(timeStr);
        if (m.find()) {
            return Optional.of(m);
        }
        m = DAWN.matcher(timeStr);
        if (m.find()) {
            return Optional.of(m);
        }
        m = HOUR_POINT.matcher(timeStr);
        if (m.find()) {
            return Optional.of(m);
        }
        return Optional.empty();
    }

    private static int applyPmIfNeeded(String timeStr, int hour) {
        if ((timeStr.contains("下午") || timeStr.contains("晚上")) && hour < 12) {
            return hour + 12;
        }
        return hour;
    }

    private static String formatClock(
            LocalDateTime base, int hour, int minute, String javaFmt, boolean isPm) {
        int h = hour;
        if (isPm && h < 12) {
            h += 12;
        }
        return base.withHour(h).withMinute(minute).withSecond(0).withNano(0)
                .format(DateTimeFormatter.ofPattern(javaFmt));
    }

    /**
     * Current clock in Asia/Shanghai (matches Python {@code datetime.now(utc)+8h}).
     *
     * @return local date-time
     */
    public static LocalDateTime nowShanghai() {
        return ZonedDateTime.now(ZONE).toLocalDateTime();
    }

    private static boolean containsAny(String text, List<String> words) {
        for (String w : words) {
            if (text.contains(w)) {
                return true;
            }
        }
        return false;
    }

    private static int intGroup(Matcher m, int group) {
        return Integer.parseInt(m.group(group));
    }

    private static int intGroupOr(Matcher m, int group, int def) {
        String g = m.group(group);
        if (g == null || g.isEmpty()) {
            return def;
        }
        return Integer.parseInt(g);
    }
}

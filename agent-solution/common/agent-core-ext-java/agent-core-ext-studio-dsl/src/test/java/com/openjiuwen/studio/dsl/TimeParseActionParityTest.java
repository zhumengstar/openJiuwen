/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.rails.ActionConfig;
import com.openjiuwen.studio.dsl.rails.validators.TimeParseAction;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Optional;

/**
 * H17 parity: TimeParseAction matches Python parse_time_validator (下午加点、相对时间、Asia/Shanghai).
 *
 * @since 2026-09-28
 */
class TimeParseActionParityTest {
    private static final String FMT = "yyyy-MM-dd HH:mm";

    @Test
    void tomorrowAfternoonThree_isFifteenHundred() {
        TimeParseAction action = new TimeParseAction(new ActionConfig(Map.of("format", "%Y-%m-%d %H:%M")));
        Map<String, Object> out =
                action.execute(Map.of("arguments", Map.of("t", "明天下午3点")));
        String formatted = String.valueOf(args(out).get("t"));
        LocalDateTime expected =
                TimeParseAction.nowShanghai()
                        .plusDays(1)
                        .withHour(15)
                        .withMinute(0)
                        .withSecond(0)
                        .withNano(0);
        assertThat(formatted).isEqualTo(expected.format(DateTimeFormatter.ofPattern(FMT)));
    }

    @Test
    void fiveMinutesLater_parses() {
        LocalDateTime before = TimeParseAction.nowShanghai();
        Optional<String> out = TimeParseAction.parseTime("5分钟后", FMT);
        assertThat(out).isPresent();
        LocalDateTime parsed = LocalDateTime.parse(out.get(), DateTimeFormatter.ofPattern(FMT));
        assertThat(parsed).isAfter(before.plusMinutes(4)).isBefore(before.plusMinutes(6).plusSeconds(5));
    }

    @Test
    void threeDaysLater_parsesDate() {
        LocalDateTime before = TimeParseAction.nowShanghai();
        Optional<String> out = TimeParseAction.parseTime("3天后", FMT);
        assertThat(out).isPresent();
        LocalDateTime parsed = LocalDateTime.parse(out.get(), DateTimeFormatter.ofPattern(FMT));
        assertThat(parsed.toLocalDate()).isEqualTo(before.plusDays(3).toLocalDate());
    }

    @Test
    void nextWednesday_parsesFutureWeekday() {
        LocalDateTime now = TimeParseAction.nowShanghai();
        Optional<String> out = TimeParseAction.parseTime("下周三", FMT);
        assertThat(out).isPresent();
        LocalDateTime parsed = LocalDateTime.parse(out.get(), DateTimeFormatter.ofPattern(FMT));
        assertThat(parsed.getDayOfWeek().getValue()).isEqualTo(3);
        assertThat(parsed.toLocalDate()).isAfter(now.toLocalDate());
    }

    @Test
    void afternoonOnly_parsesOnToday() {
        Optional<String> out = TimeParseAction.parseTime("下午3点", FMT);
        LocalDateTime expected =
                TimeParseAction.nowShanghai().withHour(15).withMinute(0).withSecond(0).withNano(0);
        assertThat(out).contains(expected.format(DateTimeFormatter.ofPattern(FMT)));
    }

    @Test
    void unparseable_returnsOriginal() {
        TimeParseAction action = new TimeParseAction(new ActionConfig(Map.of("format", "%Y-%m-%d %H:%M")));
        Map<String, Object> out =
                action.execute(Map.of("arguments", Map.of("t", "随便聊聊")));
        assertThat(args(out).get("t")).isEqualTo("随便聊聊");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> args(Map<String, Object> out) {
        Object a = out.get("arguments");
        if (a instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        return out;
    }
}

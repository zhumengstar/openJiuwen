/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.rails.formatters;

import com.openjiuwen.studio.dsl.rails.ActionConfig;
import com.openjiuwen.studio.dsl.rails.ValidateAction;

import java.time.format.DateTimeFormatter;
import java.time.LocalDateTime;

/**
 * date_time_format — parse via {@link DateUtilCompatibleParser} (dateutil-compatible fuzzy parse).
 *
 * @since 2026-08-25
 */
public final class DateTimeFormatValidateAction extends ValidateAction {
    /**
     * DateTimeFormatValidateAction.
     *
     * @param config config
     */
    public DateTimeFormatValidateAction(ActionConfig config) {
        super(config);
    }

    /**
     * validateField.
     *
     * @param fieldName fieldName
     * @param value value
     * @return result
     * @since 0.1.0
     */

    @Override
    protected ValidationResult validateField(String fieldName, Object value) {
        Object target = extraArgs.get(fieldName);
        if (target == null) {
            return ValidationResult.ok(value);
        }
        if (!(value instanceof String s) || s.isBlank()) {
            return ValidationResult.fail();
        }
        String trimmed = s.trim();
        String targetFmt = toJavaPattern(String.valueOf(target));
        try {
            // L1#34 / oracle: when value already matches target format, return original (no reformat).
            if (matchesTargetFormat(trimmed, targetFmt)) {
                return ValidationResult.ok(trimmed);
            }
            LocalDateTime dt = tryParse(trimmed);
            if (dt == null) {
                return ValidationResult.fail();
            }
            return ValidationResult.ok(dt.format(DateTimeFormatter.ofPattern(targetFmt)));
        } catch (NullPointerException | ClassCastException
            | IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException e) {
            return ValidationResult.fail();
        }
    }

    private static boolean matchesTargetFormat(String value, String javaFmt) {
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern(javaFmt);
        try {
            LocalDateTime.parse(value, fmt);
            return true;
        } catch (java.time.format.DateTimeParseException ignored) {
            // fall through to date-only
        }
        try {
            java.time.LocalDate.parse(value, fmt);
            return true;
        } catch (java.time.format.DateTimeParseException ignored) {
            return false;
        }
    }

    /**
     * tryParse.
     *
     * @param value value
     * @return result
     * @since 0.1.0
     */
    public static LocalDateTime tryParse(String value) {
        return DateUtilCompatibleParser.tryParse(value).orElse(null);
    }

    /**
     * toJavaPattern.
     *
     * @param py py
     * @return result
     * @since 0.1.0
     */
    public static String toJavaPattern(String py) {
        return py.replace("%Y", "yyyy")
                .replace("%m", "MM")
                .replace("%d", "dd")
                .replace("%H", "HH")
                .replace("%M", "mm")
                .replace("%S", "ss");
    }
}

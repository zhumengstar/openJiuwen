/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.cron;

import com.cronutils.model.Cron;
import com.cronutils.model.CronType;
import com.cronutils.model.definition.CronDefinition;
import com.cronutils.model.definition.CronDefinitionBuilder;
import com.cronutils.model.time.ExecutionTime;
import com.cronutils.parser.CronParser;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Cron expression parsing and validation utilities.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.cron.cron_expr} module (3 functions). Python uses the {@code croniter}
 * library with Quartz 7-field format ({@code second_at_beginning=True}); Java uses {@code cron-utils} 9.2.1 with the
 * Quartz 7-field {@link CronDefinition}. The 7-field format is
 * {@code "<second> <minute> <hour> <day-of-month> <month> <day-of-week> <year>"}
 * where day-of-week is the literal {@code "?"} (Quartz convention).
 *
 * @since 0.2.0
 */
public final class CronExpr {

    private CronExpr() {
    }

    /** Quartz 7-field cron definition (shared singleton — the definition is immutable). */
    private static final CronDefinition QUARTZ_DEF = CronDefinitionBuilder.instanceDefinitionFor(CronType.QUARTZ);
    private static final CronParser QUARTZ_PARSER = new CronParser(QUARTZ_DEF);

    /**
     * Count the whitespace-separated fields in an expression.
     *
     * @param expr cron expression
     * @return field count
     * @since 0.2.0
     */
    public static int cronFieldCount(String expr) {
        if (expr == null || expr.isEmpty()) {
            return 0;
        }
        return expr.trim().split("\\s+").length;
    }

    /**
     * Convert an ISO-8601 timestamp to a 7-field Quartz cron expression.
     *
     * <p>Mirrors Python's {@code iso_to_seven_field_cron(at_iso, timezone)}. Returns
     * {@code "<second> <minute> <hour> <day> <month> ? <year>"}.
     *
     * @param atIso ISO-8601 timestamp
     * @param timezone target timezone
     * @return 7-field Quartz cron string
     * @since 0.2.0
     */
    public static String isoToSevenFieldCron(String atIso, String timezone) {
        if (atIso == null || atIso.isEmpty()) {
            throw new IllegalArgumentException("at_iso is empty");
        }
        String s = atIso.trim();
        if (s.endsWith("Z")) {
            s = s.substring(0, s.length() - 1) + "+00:00";
        }
        ZonedDateTime dt = ZonedDateTime.parse(s, DateTimeFormatter.ISO_DATE_TIME)
                .withZoneSameInstant(ZoneId.of(timezone));
        // Quartz: second minute hour day-of-month month day-of-week(?) year
        return String.format("%d %d %d %d %d ? %d",
                dt.getSecond(), dt.getMinute(), dt.getHour(),
                dt.getDayOfMonth(), dt.getMonthValue(), dt.getYear());
    }

    /**
     * Normalize a cron expression to 7-field Quartz format.
     *
     * <p>Mirrors Python's {@code normalize_cron_expr(raw)}. A 5-field expression
     * ({@code minute hour day month dow}) is prepended with {@code "0"} (second) and appended with
     * {@code "*"} (year). A 7-field expression is returned unchanged. Any other field count raises
     * {@link IllegalArgumentException}.
     *
     * @param raw raw cron expression
     * @return normalized 7-field Quartz cron string
     * @since 0.2.5
     */
    public static String normalizeCronExpr(String raw) {
        String s = raw == null ? "" : raw.trim();
        int n = cronFieldCount(s);
        if (n == 5) {
            return "0 " + s + " *";
        }
        if (n == 7) {
            return s;
        }
        throw new IllegalArgumentException(
                "cron_expr must have 5 or 7 fields, got " + n + " fields. "
                        + "5-field: minute hour day month dow. "
                        + "7-field (Quartz): second minute hour day month dow year.");
    }

    /**
     * Validate a cron expression (5-field or 7-field Quartz format) and timezone.
     *
     * <p>Mirrors Python's {@code validate_cron_expression(expr, timezone)}. A 5-field expression
     * is auto-normalized to 7-field by prepending {@code second=0} and appending {@code year=*}.
     * Raises {@link IllegalArgumentException} on failure: empty expression, wrong field count,
     * invalid expression syntax, or invalid timezone.
     *
     * @param expr cron expression
     * @param timezone timezone id
     * @since 0.2.0
     */
    public static void validateCronExpression(String expr, String timezone) {
        if (expr == null || expr.isEmpty()) {
            throw new IllegalArgumentException("cron_expr is empty");
        }
        String raw = expr.trim();
        String normalized = normalizeCronExpr(raw);
        try {
            ZoneId.of(timezone);
        } catch (Exception e) {
            throw new IllegalArgumentException("invalid timezone: " + timezone, e);
        }
        try {
            Cron cron = QUARTZ_PARSER.parse(normalized);
            ExecutionTime.forCron(cron);
        } catch (Exception e) {
            throw new IllegalArgumentException("invalid cron expression: '" + raw + "'", e);
        }
    }
}

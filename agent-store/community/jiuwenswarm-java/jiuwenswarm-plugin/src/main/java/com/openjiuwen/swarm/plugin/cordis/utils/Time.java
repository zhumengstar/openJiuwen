package com.openjiuwen.swarm.plugin.cordis.utils;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * cosmokit {@code Time} — {@code template(fmt)} for wall-clock formatting,
 * {@code format(ms)} for humanized durations, {@code parse(str)} for
 * parsing duration strings.
 *
 * <p>TS uses 12-hour {@code hh} in {@code showTime} defaults
 * ("yyyy-MM-dd hh:mm:ss "); {@link DateTimeFormatter} {@code hh} is also
 * 12-hour so the mapping is direct.
 */
public final class Time {

    private static final ZoneId ZONE = ZoneId.systemDefault();

    private Time() {
    }

    /**
     * cosmokit {@code Time.template(fmt, date?)} — format the current (or
     * given) timestamp using a TS-style template. We translate TS format
     * tokens to {@link DateTimeFormatter} patterns.
     */
    public static String template(String fmt) {
        return template(fmt, System.currentTimeMillis());
    }

    public static String template(String fmt, long timestamp) {
        String pattern = translateTemplate(fmt);
        DateTimeFormatter f = DateTimeFormatter.ofPattern(pattern, Locale.ROOT);
        return Instant.ofEpochMilli(timestamp).atZone(ZONE).format(f);
    }

    /**
     * cosmokit {@code Time.format(ms)} — humanized duration like
     * {@code "1d 2h 3m 4s"}, {@code "5m 6s"}, or {@code "123ms"}.
     */
    public static String format(long ms) {
        if (ms < 0) return "-" + format(-ms);
        long s = ms / 1000;
        long msRem = ms % 1000;
        long m = s / 60;
        long sRem = s % 60;
        long h = m / 60;
        long mRem = m % 60;
        long d = h / 24;
        long hRem = h % 24;

        if (d > 0) return d + "d " + hRem + "h " + mRem + "m " + sRem + "s";
        if (h > 0) return h + "h " + mRem + "m " + sRem + "s";
        if (m > 0) return m + "m " + sRem + "s";
        if (s > 0) return s + "s";
        return msRem + "ms";
    }

    /**
     * cosmokit {@code Time.parse(str)} — parse a duration string like
     * {@code "1d2h3m4s"} or {@code "500ms"} into milliseconds.
     */
    public static long parse(String str) {
        if (str == null || str.isEmpty()) return 0;
        long total = 0;
        int i = 0;
        while (i < str.length()) {
            int j = i;
            while (j < str.length() && (Character.isDigit(str.charAt(j)) || str.charAt(j) == '.')) j++;
            if (j == i) {
                i++;
                continue;
            }
            double num = Double.parseDouble(str.substring(i, j));
            int k = j;
            while (k < str.length() && Character.isLetter(str.charAt(k))) k++;
            String unit = str.substring(j, k).toLowerCase();
            i = k;
            total += switch (unit) {
                case "ms" -> num;
                case "s", "" -> num * 1000;
                case "m" -> num * 60 * 1000;
                case "h" -> num * 60 * 60 * 1000;
                case "d" -> num * 24 * 60 * 60 * 1000;
                default -> num * 1000;
            };
        }
        return total;
    }

    /**
     * Translate a cosmokit/TS date template into a {@link DateTimeFormatter} pattern.
     */
    private static String translateTemplate(String fmt) {
        // cosmokit uses the same tokens as Date#toLocaleString-ish patterns.
        // Common ones map directly: yyyy MM dd hh mm ss SSS.
        // cosmokit's hh is 12-hour; HH is 24-hour.
        return fmt;
    }

    /**
     * {@link Duration}-based variant for tests.
     */
    public static String format(Duration d) {
        return format(d.toMillis());
    }
}

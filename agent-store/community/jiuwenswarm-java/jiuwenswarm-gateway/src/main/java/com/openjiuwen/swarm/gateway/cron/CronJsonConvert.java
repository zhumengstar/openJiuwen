/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.cron;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.SwarmException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Convert cron-job JSON between the flat jiuwenclaw format and the nested OpenClaw format.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.cron.cron_json_convert} module. The flat format uses top-level
 * {@code cron_expr}/{@code timezone}/{@code targets} fields; the nested OpenClaw format wraps these in
 * {@code schedule{kind,expr,tz}} and {@code delivery{channel}} sub-objects. The CLI entry point {@link #main(String[])}
 * mirrors Python's {@code argparse}-based {@code main(argv)}.
 *
 * @since 0.2.0
 */
public final class CronJsonConvert {

    private static final Logger LOG = LoggerFactory.getLogger(CronJsonConvert.class);

    private static final Map<String, String> EXTERNAL_TO_INTERNAL_CHANNELS = Map.of("webchat", "web");
    private static final Map<String, String> INTERNAL_TO_EXTERNAL_CHANNELS = Map.of("web", "webchat");

    private CronJsonConvert() {
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readJson(Path path) {
        try {
            String content = Files.readString(path);
            Map<String, Object> data = Json.MAPPER.readValue(content, Map.class);
            if (!(data instanceof Map)) {
                throw new IllegalArgumentException("Top-level JSON must be an object");
            }
            data.putIfAbsent("version", 1);
            data.putIfAbsent("jobs", new ArrayList<>());
            return data;
        } catch (Exception e) {
            throw new SwarmException("failed to read " + path + ": " + e.getMessage(), e);
        }
    }

    private static void writeJson(Path path, Map<String, Object> data) {
        try {
            Files.createDirectories(path.getParent());
            String json = Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(data);
            Files.writeString(path, json);
        } catch (Exception e) {
            throw new SwarmException("failed to write " + path + ": " + e.getMessage(), e);
        }
    }

    /**
     * Convert a nested OpenClaw cron-job dict to the flat jiuwenclaw format.
     *
     * <p>If the dict is already flat (has {@code cron_expr} and {@code timezone}), returns it unchanged.
     *
     * @param data source dict
     * @return flat dict
     * @since 0.2.0
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> convertCronJobDictToFlat(Map<String, Object> data) {
        if (data == null || data.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Object cronExpr = data.get("cron_expr");
        Object tz = data.get("timezone");
        if (cronExpr != null && !String.valueOf(cronExpr).isBlank()
                && tz != null && !String.valueOf(tz).isBlank()) {
            return data;
        }
        // Nested format: read schedule
        Object schedObj = data.get("schedule");
        if (!(schedObj instanceof Map<?, ?> sched)) {
            return data;
        }
        String kind = strOr(sched.get("kind"), "").toLowerCase(Locale.ROOT);
        String expr;
        String timezone;
        if ("cron".equals(kind)) {
            expr = String.valueOf(sched.get("expr"));
            timezone = String.valueOf(sched.get("tz"));
        } else if ("at".equals(kind)) {
            String atRaw = String.valueOf(sched.get("at"));
            timezone = strOr(sched.get("tz"), "UTC");
            try {
                expr = CronExpr.isoToSevenFieldCron(atRaw, timezone);
            } catch (Exception e) {
                return data;
            }
        } else {
            return data;
        }
        int wakeOffsetSeconds = 300;
        // Description from description, name, or payload.text
        String desc = strOr(data.get("description"), strOr(data.get("name"), ""));
        Object payload = data.get("payload");
        if (payload instanceof Map<?, ?> pm && "systemEvent".equals(String.valueOf(pm.get("kind")))) {
            desc = strOr(pm.get("text"), desc);
        }
        // Targets from delivery.channel or data.targets, mapped to internal
        String targets;
        Object delivery = data.get("delivery");
        if (delivery instanceof Map<?, ?> dm) {
            targets = strOr(dm.get("channel"), "");
        } else {
            targets = strOr(data.get("targets"), "");
        }
        targets = EXTERNAL_TO_INTERNAL_CHANNELS.getOrDefault(targets, targets);
        // created_at / updated_at
        Double createdAt = toFloatOr(data.get("created_at"), msToFloat(data.get("createdAtMs")));
        Double updatedAt = toFloatOr(data.get("updated_at"), msToFloat(data.get("updatedAtMs")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", data.get("id"));
        out.put("name", data.get("name"));
        out.put("enabled", boolOr(data.get("enabled"), true));
        out.put("cron_expr", expr);
        out.put("timezone", timezone);
        out.put("wake_offset_seconds", wakeOffsetSeconds);
        out.put("description", desc);
        out.put("targets", targets);
        out.put("created_at", createdAt);
        out.put("updated_at", updatedAt);
        return out;
    }

    /**
     * Convert a flat jiuwenclaw cron-job dict to the nested OpenClaw format.
     *
     * @param flatJob flat dict
     * @return nested dict
     * @since 0.2.0
     */
    public static Map<String, Object> convertFlatCronJobToOpenClawDict(Map<String, Object> flatJob) {
        String targetsInternal = strOr(flatJob.get("targets"), "");
        String targetsExternal = INTERNAL_TO_EXTERNAL_CHANNELS.getOrDefault(targetsInternal, targetsInternal);
        String wakeMode = "now";
        Double createdAt = toFloat(flatJob.get("created_at"));
        Double updatedAt = toFloat(flatJob.get("updated_at"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", flatJob.get("id"));
        out.put("name", flatJob.get("name"));
        out.put("enabled", boolOr(flatJob.get("enabled"), true));
        out.put("description", flatJob.getOrDefault("description", ""));
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("kind", "cron");
        schedule.put("expr", flatJob.get("cron_expr"));
        schedule.put("tz", flatJob.get("timezone"));
        schedule.put("staggerMs", 0);
        out.put("schedule", schedule);
        out.put("sessionTarget", "main");
        out.put("wakeMode", wakeMode);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("kind", "systemEvent");
        payload.put("text", flatJob.getOrDefault("description", ""));
        out.put("payload", payload);
        out.put("deleteAfterRun", boolOr(flatJob.get("delete_after_run"), false));
        Map<String, Object> delivery = new LinkedHashMap<>();
        delivery.put("mode", "announce");
        delivery.put("channel", targetsExternal);
        out.put("delivery", delivery);
        if (createdAt != null) {
            out.put("createdAtMs", (long) (createdAt * 1000));
        }
        if (updatedAt != null) {
            out.put("updatedAtMs", (long) (updatedAt * 1000));
        }
        return out;
    }

    /**
     * Convert a file of cron jobs between formats.
     *
     * @param inputPath input file
     * @param outputPath output file
     * @param toFormat {@code "jiuwenclaw"} or {@code "openclaw"}
     * @since 0.2.0
     */
    @SuppressWarnings("unchecked")
    public static void convertFile(Path inputPath, Path outputPath, String toFormat) {
        Map<String, Object> data = readJson(inputPath);
        List<Map<String, Object>> jobs = (List<Map<String, Object>>) data.getOrDefault("jobs", new ArrayList<>());
        List<Map<String, Object>> outJobs = new ArrayList<>();
        for (Map<String, Object> job : jobs) {
            if ("jiuwenclaw".equals(toFormat)) {
                outJobs.add(convertCronJobDictToFlat(job));
            } else if ("openclaw".equals(toFormat)) {
                outJobs.add(convertFlatCronJobToOpenClawDict(convertCronJobDictToFlat(job)));
            } else {
                throw new IllegalArgumentException("Unknown to_format: " + toFormat);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", 1);
        out.put("jobs", outJobs);
        writeJson(outputPath, out);
    }

    /**
     * CLI entry point mirroring Python's {@code main(argv)}.
     *
     * <p>Usage: {@code CronJsonConvert --input <path> --output <path> --to jiuwenclaw|openclaw}
     *
     * @param argv command-line arguments
     * @return 0 on success, 1 on error
     * @since 0.2.0
     */
    public static int main(String[] argv) {
        Path input = null;
        Path output = null;
        String toFormat = null;
        for (int i = 0; i < argv.length; i++) {
            switch (argv[i]) {
                case "--input" -> input = Path.of(argv[++i]).toAbsolutePath();
                case "--output" -> output = Path.of(argv[++i]).toAbsolutePath();
                case "--to" -> toFormat = argv[++i];
                default -> {
                    LOG.error("Unknown argument: {}", argv[i]);
                    return 1;
                }
            }
        }
        if (input == null || output == null || toFormat == null) {
            LOG.error("Usage: CronJsonConvert --input <path> --output <path> --to jiuwenclaw|openclaw");
            return 1;
        }
        if (!toFormat.equals("jiuwenclaw") && !toFormat.equals("openclaw")) {
            LOG.error("--to must be jiuwenclaw or openclaw");
            return 1;
        }
        try {
            convertFile(input, output, toFormat);
            return 0;
        } catch (Exception e) {
            LOG.error("conversion failed: {}", e.getMessage());
            return 1;
        }
    }

    private static String strOr(Object v, String def) {
        if (v == null) {
            return def;
        }
        String s = String.valueOf(v);
        return s.isEmpty() ? def : s;
    }

    private static boolean boolOr(Object v, boolean def) {
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof String s) {
            return Boolean.parseBoolean(s);
        }
        return def;
    }

    private static Double toFloat(Object v) {
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        return null;
    }

    private static Double toFloatOr(Object v, Double def) {
        Double f = toFloat(v);
        return f != null ? f : def;
    }

    private static Double msToFloat(Object v) {
        if (v instanceof Number n) {
            return n.doubleValue() / 1000.0;
        }
        return null;
    }
}

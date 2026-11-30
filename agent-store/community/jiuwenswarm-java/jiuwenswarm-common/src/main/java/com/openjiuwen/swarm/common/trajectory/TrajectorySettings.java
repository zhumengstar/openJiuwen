/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.trajectory;

import java.util.Map;

/**
 * Settings of the trajectory UI persistence pipeline, read from the
 * {@code trajectory_ui} block of {@code config.yaml}.
 *
 * <p>Defaults mirror the Python swarm template: enabled off, 7 retention
 * days, a 4096-entry queue, 64-record writer batches, 200 ms flush interval
 * and a 4 MiB detail projection budget.</p>
 *
 * @param enabled whether the trajectory pipeline (store, HTTP routes, WS
 *                hints) is active
 * @param dbPath session database root; blank resolves to
 *                {@code <workspace>/.trace}
 * @param retentionDays SQLite trajectory retention window in days
 * @param queueSize per-session bounded write queue capacity
 * @param batchSize maximum records per writer transaction
 * @param flushIntervalMs maximum writer wait before flushing a partial batch
 * @param detailMaxBytes budget limiting the raw projection of one detail
 *                response; oversized spans are served through the raw endpoint
 * @since 0.2.5
 */
public record TrajectorySettings(boolean enabled, String dbPath, int retentionDays,
                                 int queueSize, int batchSize, int flushIntervalMs,
                                 int detailMaxBytes) {

    /** Default retention window in days. */
    public static final int DEFAULT_RETENTION_DAYS = 7;

    /** Default per-session queue capacity. */
    public static final int DEFAULT_QUEUE_SIZE = 4096;

    /** Default writer batch size. */
    public static final int DEFAULT_BATCH_SIZE = 64;

    /** Default flush interval in milliseconds. */
    public static final int DEFAULT_FLUSH_INTERVAL_MS = 200;

    /** Default detail projection budget (4 MiB). */
    public static final int DEFAULT_DETAIL_MAX_BYTES = 4 * 1024 * 1024;

    private static final int MAX_QUEUE_SIZE = 1 << 16;
    private static final int MAX_BATCH_SIZE = 4096;
    private static final int MAX_FLUSH_INTERVAL_MS = 10_000;

    /**
     * Disabled defaults used when the config block is absent.
     *
     * @return disabled settings
     */
    public static TrajectorySettings disabled() {
        return new TrajectorySettings(false, "", DEFAULT_RETENTION_DAYS, DEFAULT_QUEUE_SIZE,
                DEFAULT_BATCH_SIZE, DEFAULT_FLUSH_INTERVAL_MS, DEFAULT_DETAIL_MAX_BYTES);
    }

    /**
     * Parse settings from the raw {@code trajectory_ui} config map.
     *
     * @param block the config map, may be null
     * @return parsed settings with clamped bounds and defaults
     */
    public static TrajectorySettings fromConfig(Map<String, Object> block) {
        if (block == null) {
            return disabled();
        }
        boolean enabled = truthy(block.get("enabled"));
        String dbPath = block.get("db_path") instanceof String path ? path : "";
        int retentionDays = intOf(block.get("retention_days"), DEFAULT_RETENTION_DAYS, 1, 365);
        int queueSize = intOf(block.get("queue_size"), DEFAULT_QUEUE_SIZE, 16, MAX_QUEUE_SIZE);
        int batchSize = intOf(block.get("batch_size"), DEFAULT_BATCH_SIZE, 1, MAX_BATCH_SIZE);
        int flushIntervalMs = intOf(block.get("flush_interval_ms"), DEFAULT_FLUSH_INTERVAL_MS,
                10, MAX_FLUSH_INTERVAL_MS);
        int detailMaxBytes = intOf(block.get("detail_max_bytes"), DEFAULT_DETAIL_MAX_BYTES,
                64 * 1024, 64 * 1024 * 1024);
        return new TrajectorySettings(enabled, dbPath, retentionDays, queueSize, batchSize,
                flushIntervalMs, detailMaxBytes);
    }

    private static boolean truthy(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        return value instanceof String text && "true".equalsIgnoreCase(text.trim());
    }

    private static int intOf(Object value, int fallback, int minimum, int maximum) {
        int parsed = fallback;
        if (value instanceof Number number) {
            parsed = number.intValue();
        } else if (value instanceof String text) {
            try {
                parsed = Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return Math.max(minimum, Math.min(maximum, parsed));
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.memory.dreaming;

import com.openjiuwen.swarm.common.Config;

import java.util.Map;

/**
 * Configuration for the dreaming pipeline.
 *
 * <p>Translates {@code dreaming/sweeper.py::DreamingConfig}.
 * <p>Only the two fields that need external control are kept: {@code enabled}
 * and {@code intervalSeconds}. Everything else in {@code sweeper.py} is a
 * module-level constant.
 *
 * @since 0.2.5
 */
public final class DreamingConfig {

    private final boolean enabled;
    private final double intervalSeconds;

    public DreamingConfig() {
        this(false, 14400.0);
    }

    public DreamingConfig(boolean enabled, double intervalSeconds) {
        this.enabled = enabled;
        this.intervalSeconds = intervalSeconds;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public double getIntervalSeconds() {
        return intervalSeconds;
    }

    /**
     * Load configuration from {@code config.yaml memory.dreaming.{mode}}.
     *
     * <p>Env overrides: {@code DREAMING_{MODE}_ENABLED} (truthy: true/1/yes),
     * {@code DREAMING_INTERVAL} (seconds).
     *
     * @param mode dreaming mode ("code" or "agent")
     * @return loaded config, or {@code enabled=false} on any error
     */
    @SuppressWarnings("unchecked")
    public static DreamingConfig load(String mode) {
        if (mode == null || mode.isEmpty()) {
            mode = "code";
        }
        try {
            Map<String, Object> cfg = Config.getConfig();
            Object memObj = cfg.get("memory");
            Map<String, Object> mem = memObj instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            Object dreamObj = mem.get("dreaming");
            Map<String, Object> dreaming = dreamObj instanceof Map<?, ?> d ? (Map<String, Object>) d : Map.of();
            Object modeObj = dreaming.get(mode);
            Map<String, Object> raw = modeObj instanceof Map<?, ?> mo ? (Map<String, Object>) mo : Map.of();

            String envKey = "DREAMING_" + mode.toUpperCase() + "_ENABLED";
            String envVal = System.getenv(envKey);
            boolean enabled;
            if (envVal != null) {
                String lower = envVal.toLowerCase();
                enabled = "true".equals(lower) || "1".equals(lower) || "yes".equals(lower);
            } else {
                Object enabledObj = raw.get("enabled");
                enabled = enabledObj instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(enabledObj));
            }

            String intervalEnv = System.getenv("DREAMING_INTERVAL");
            double interval = 14400.0;
            if (intervalEnv != null && !intervalEnv.isEmpty()) {
                interval = Double.parseDouble(intervalEnv);
            } else {
                Object intervalObj = raw.get("interval_seconds");
                if (intervalObj instanceof Number n) {
                    interval = n.doubleValue();
                } else if (intervalObj != null) {
                    interval = Double.parseDouble(String.valueOf(intervalObj));
                }
            }
            return new DreamingConfig(enabled, interval);
        } catch (Exception exc) {
            return new DreamingConfig();
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.schema;

import java.util.HashMap;
import java.util.Map;

/**
 * Agent / code / team run-mode enumeration.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.schema.message.Mode} enum. The legacy {@code agent.plan} /
 * {@code agent.fast} values are retained for backwards-compatible deserialization, but
 * {@link #fromRaw(Object, Mode)} normalizes them to {@link #AGENT}; bare {@code "plan"} / {@code "fast"}
 * (the CLI aliases) also normalize to {@link #AGENT}.
 *
 * @since 0.2.0
 */
public enum Mode {
    AGENT("agent"),
    AGENT_PLAN("agent.plan"),
    AGENT_FAST("agent.fast"),
    CODE_PLAN("code.plan"),
    CODE_NORMAL("code.normal"),
    CODE_TEAM("code.team"),
    TEAM("team"),
    TEAM_PLAN_NORMAL("team.plan.normal"),
    TEAM_PLAN_CODE("team.plan.code");

    private final String value;

    Mode(String value) {
        this.value = value;
    }

    /**
     * Wire string value (e.g. {@code "agent"}).
     *
     * @return the wire mode name
     * @since 0.2.0
     */
    public String value() {
        return value;
    }

    private static final Map<String, Mode> VALUE_INDEX = new HashMap<>();
    static {
        for (Mode m : values()) {
            VALUE_INDEX.put(m.value, m);
        }
    }

    /**
     * Parse a raw mode value, normalizing legacy aliases.
     *
     * <p>Mirrors Python {@code Mode.from_raw}:
     * <ul>
     *   <li>A {@link Mode} that is {@link #AGENT_PLAN} or {@link #AGENT_FAST} normalizes to {@link #AGENT}.</li>
     *   <li>Any other {@link Mode} is returned as-is.</li>
     *   <li>A non-String value yields the {@code defaultMode} (or {@link #AGENT}).</li>
     *   <li>Any string whose first dot-segment is {@code "agent"} (so {@code "agent"}, {@code "agent.plan"},
     *       {@code "agent.fast"}) normalizes to {@link #AGENT}.</li>
     *   <li>Bare {@code "plan"} / {@code "fast"} (CLI {@code MODE_ALIASES}) explicitly normalize to {@link #AGENT}.</li>
     *   <li>{@code "team.plan"} normalizes to {@link #TEAM_PLAN_NORMAL}.</li>
     *   <li>Otherwise a case-insensitive lookup is attempted; unknown strings yield the fallback.</li>
     * </ul>
     *
     * @param rawMode raw input (a {@link Mode}, a {@link String}, or anything else)
     * @param defaultMode fallback when {@code rawMode} is blank/unknown ({@code null} → {@link #AGENT})
     * @return the resolved mode
     * @since 0.2.0
     */
    public static Mode fromRaw(Object rawMode, Mode defaultMode) {
        Mode fallback = defaultMode != null ? defaultMode : AGENT;
        if (rawMode instanceof Mode m) {
            if (m == AGENT_PLAN || m == AGENT_FAST) {
                return AGENT;
            }
            return m;
        }
        if (!(rawMode instanceof String s)) {
            return fallback;
        }
        String normalized = s.strip().toLowerCase();
        if (normalized.isEmpty()) {
            return fallback;
        }
        if (normalized.split("\\.", 2)[0].equals("agent")) {
            return AGENT;
        }
        if (normalized.equals("plan") || normalized.equals("fast")) {
            return AGENT;
        }
        if (normalized.equals("team.plan")) {
            return TEAM_PLAN_NORMAL;
        }
        return VALUE_INDEX.getOrDefault(normalized, fallback);
    }

    /**
     * Convenience overload defaulting the fallback to {@link #AGENT}.
     *
     * @param rawMode raw input
     * @return the resolved mode
     * @since 0.2.0
     */
    public static Mode fromRaw(Object rawMode) {
        return fromRaw(rawMode, AGENT);
    }

    /**
     * Output the runtime mode value, normalizing legacy {@code agent.plan} / {@code agent.fast} to {@code "agent"}.
     *
     * <p>Mirrors Python {@code Mode.to_runtime_mode}.
     *
     * @return the wire mode string
     * @since 0.2.0
     */
    public String toRuntimeMode() {
        if (this == AGENT_PLAN || this == AGENT_FAST) {
            return AGENT.value;
        }
        return value;
    }
}

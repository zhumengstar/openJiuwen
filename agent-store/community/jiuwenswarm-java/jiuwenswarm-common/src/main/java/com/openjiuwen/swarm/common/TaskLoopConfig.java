package com.openjiuwen.swarm.common;

import java.util.Map;

/**
 * Task-loop configuration helpers.
 *
 * <p>Mirrors {@code jiuwenswarm/common/task_loop_config.py}.
 */
public final class TaskLoopConfig {

    private TaskLoopConfig() {
    }

    /**
     * Resolve the per-round timeout; an omitted/null value means no limit.
     *
     * @param config the {@code react} section of the configuration
     * @return the timeout in seconds, or {@code null} when no limit is set
     * @throws IllegalArgumentException when the value is present but invalid
     */
    public static Double resolveTaskLoopCompletionTimeout(Map<String, ?> config) {
        if (config == null) {
            return null;
        }
        Object raw = config.get("completion_timeout");
        if (raw == null || "".equals(raw)) {
            return null;
        }
        if (raw instanceof Boolean) {
            throw new IllegalArgumentException("react.completion_timeout must be a positive number or null");
        }
        double timeout;
        try {
            if (raw instanceof Number n) {
                timeout = n.doubleValue();
            } else {
                timeout = Double.parseDouble(String.valueOf(raw));
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("react.completion_timeout must be a positive number or null", e);
        }
        if (!Double.isFinite(timeout) || timeout <= 0) {
            throw new IllegalArgumentException("react.completion_timeout must be greater than zero or null");
        }
        return timeout;
    }
}

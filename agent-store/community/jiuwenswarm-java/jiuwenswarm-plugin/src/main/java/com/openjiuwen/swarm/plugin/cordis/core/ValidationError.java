package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.List;

/**
 * TS {@code class ValidationError extends TypeError} — thrown by
 * {@code resolveConfig} when a plugin's {@code Config} schema rejects
 * {@code config}. Mirrors {@code @standard-schema/spec} result shape.
 */
public class ValidationError extends RuntimeException {

    private final List<Issue> issues;

    public ValidationError(List<Issue> issues) {
        super(formatMessage(issues));
        this.issues = issues;
    }

    private static String formatMessage(List<Issue> issues) {
        StringBuilder sb = new StringBuilder("invalid config:\n");
        for (Issue i : issues) {
            if (i.path != null && !i.path.isEmpty()) {
                sb.append("  - ").append(i.message).append(" (at ").append(String.join(".", i.path)).append(")\n");
            } else {
                sb.append("  - ").append(i.message).append("\n");
            }
        }
        return sb.toString().trim();
    }

    public List<Issue> issues() {
        return issues;
    }

    public record Issue(String message, List<String> path) {
    }
}

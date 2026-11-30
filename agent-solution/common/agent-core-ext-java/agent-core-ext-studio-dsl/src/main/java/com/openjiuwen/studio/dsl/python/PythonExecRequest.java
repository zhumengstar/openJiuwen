/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.python;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * PythonExecRequest for Studio DSL node-type extension (FEAT-031).
 *
 * @since 2026-08-17
 */
public final class PythonExecRequest {
    /** Bare interpreter names allowed by default (no path separators). */
    private static final Pattern DEFAULT_INTERPRETER =
            Pattern.compile("(?i)^python3(\\.\\d{1,2})?$|^python$");

    /**
     * Optional comma-separated extras via {@code studio.dsl.python.allowedInterpreters}
     * (env or system property) for site-specific absolute paths.
     */
    private static final String ALLOW_PROP = "studio.dsl.python.allowedInterpreters";

    private final String nodeId;
    private final String script;
    private final Map<String, Object> inputs;
    private final long timeoutMs;
    private final String interpreter;
    private final String tenantId;
    private final String workflowExecutionId;
    private final String workdirRoot;
    private final boolean inheritEnv;
    private final List<String> envWhitelist;

    /**
     * PythonExecRequest.
     *
     * @param nodeId nodeId
     * @param script script
     * @param inputs inputs
     * @param timeoutMs timeoutMs
     * @param interpreter interpreter
     */
    public PythonExecRequest(
            String nodeId,
            String script,
            Map<String, Object> inputs,
            long timeoutMs,
            String interpreter) {
        this(nodeId, script, inputs, timeoutMs, interpreter, null, null, null, false, List.of("PATH", "LANG"));
    }

    /**
     * PythonExecRequest.
     *
     * @param nodeId nodeId
     * @param script script
     * @param inputs inputs
     * @param timeoutMs timeoutMs
     * @param interpreter interpreter
     * @param tenantId tenantId
     * @param workflowExecutionId workflowExecutionId
     * @param workdirRoot workdirRoot
     * @param inheritEnv inheritEnv
     * @param envWhitelist envWhitelist
     */
    public PythonExecRequest(
            String nodeId,
            String script,
            Map<String, Object> inputs,
            long timeoutMs,
            String interpreter,
            String tenantId,
            String workflowExecutionId,
            String workdirRoot,
            boolean inheritEnv,
            List<String> envWhitelist) {
        this.nodeId = nodeId;
        this.script = script;
        this.inputs = inputs;
        this.timeoutMs = timeoutMs;
        this.interpreter = normalizeInterpreter(interpreter);
        this.tenantId = tenantId;
        this.workflowExecutionId = workflowExecutionId;
        this.workdirRoot = workdirRoot;
        this.inheritEnv = inheritEnv;
        this.envWhitelist = envWhitelist == null ? List.of() : List.copyOf(envWhitelist);
    }

    /**
     * Normalize and allow-list interpreter used as {@code ProcessBuilder} argv[0].
     *
     * @param interpreter configured interpreter (blank → {@code python3})
     * @return allowed interpreter token
     */
    static String normalizeInterpreter(String interpreter) {
        String raw = interpreter == null || interpreter.isBlank() ? "python3" : interpreter.trim();
        if (!isAllowedInterpreter(raw)) {
            throw new IllegalArgumentException("python interpreter not allowed: " + raw);
        }
        return raw;
    }

    static boolean isAllowedInterpreter(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        if (extraAllowedInterpreters().contains(raw)) {
            return true;
        }
        if (raw.indexOf('/') >= 0 || raw.indexOf('\\') >= 0 || raw.indexOf('\0') >= 0) {
            return false;
        }
        String base = raw.toLowerCase(Locale.ROOT);
        return DEFAULT_INTERPRETER.matcher(base).matches();
    }

    private static Set<String> extraAllowedInterpreters() {
        String raw = System.getenv(ALLOW_PROP);
        if (raw == null || raw.isBlank()) {
            raw = System.getProperty(ALLOW_PROP);
        }
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * nodeId.
     *
     * @return result
     */
    public String nodeId() {
        return nodeId;
    }

    /**
     * script.
     *
     * @return result
     */
    public String script() {
        return script;
    }

    /**
     * inputs.
     *
     * @return result
     */
    public Map<String, Object> inputs() {
        return inputs;
    }

    /**
     * timeoutMs.
     *
     * @return result
     */
    public long timeoutMs() {
        return timeoutMs;
    }

    /**
     * interpreter.
     *
     * @return result
     */
    public String interpreter() {
        return interpreter;
    }

    /**
     * tenantId.
     *
     * @return result
     */
    public String tenantId() {
        return tenantId;
    }

    /**
     * workflowExecutionId.
     *
     * @return result
     */
    public String workflowExecutionId() {
        return workflowExecutionId;
    }

    /**
     * workdirRoot.
     *
     * @return result
     */
    public String workdirRoot() {
        return workdirRoot;
    }

    /**
     * inheritEnv.
     *
     * @return result
     */
    public boolean inheritEnv() {
        return inheritEnv;
    }

    /**
     * envWhitelist.
     *
     * @return result
     */
    public List<String> envWhitelist() {
        return envWhitelist;
    }
}

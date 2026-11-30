/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.python;

import com.openjiuwen.studio.dsl.contract.PythonCodeExecutor;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Selects Python executors like Python {@code CodeRunnerFactory} + {@code LOCAL_CODE_EXEC_MODE}.
 *
 * <ul>
 *   <li>{@code exec_env=local} + {@code inprocess} → {@link InprocessPythonCodeExecutor}
 *   <li>{@code exec_env=local} + {@code subprocess} → {@link SubprocessPythonCodeExecutor}
 *   <li>{@code exec_env=sandbox} → configured sandbox; if missing, fail-closed by default
 *       ({@code studio.dsl.sandbox.strict=false} / {@code STUDIO_DSL_SANDBOX_STRICT=false} allows local fallback)
 * </ul>
 *
 * <p>The sandbox is auto-installed from {@code SECURITY_SANDBOX_SERVER} (or
 * {@code studio.dsl.sandbox.server}) on first use; a host-provided executor registered through
 * {@link #setSandboxExecutor} always wins. Fail-closed is deliberate security hardening, not a
 * parity gap — see {@link #isSandboxStrict()}.</p>
 *
 * @since 2026-08-25
 */
public final class PythonCodeRunners {
    private static final Logger LOG = Logger.getLogger(PythonCodeRunners.class.getName());
    private static volatile PythonCodeExecutor sandboxExecutor;

    private PythonCodeRunners() {}

    /**
     * Optional host-provided sandbox implementation (Python SandboxCodeRunner analogue).
     *
     * @param executor executor (null clears)
     */
    public static void setSandboxExecutor(PythonCodeExecutor executor) {
        sandboxExecutor = executor;
    }

    /**
     * resolve.
     *
     * @param execEnv exec_env from node configs (local|sandbox); unknown → local
     * @param localExecMode inprocess|subprocess
     * @param fallbackSubprocess usually ctx.pythonExecutor()
     * @return result
     */
    public static PythonCodeExecutor resolve(
            String execEnv, String localExecMode, PythonCodeExecutor fallbackSubprocess) {
        String env = normalizeExecEnv(execEnv);
        if ("sandbox".equals(env)) {
            SandboxPythonCodeExecutors.autoInstallIfConfigured();
            PythonCodeExecutor sb = sandboxExecutor;
            if (sb != null) {
                return sb;
            }
            if (isSandboxStrict()) {
                throw new IllegalStateException(
                        "exec_env=sandbox but no sandbox executor configured; set SECURITY_SANDBOX_SERVER "
                                + "(or studio.dsl.sandbox.server) to enable the built-in sandbox executor, or "
                                + "call SandboxPythonCodeExecutors.install(...) / "
                                + "PythonCodeRunners.setSandboxExecutor(<PythonCodeExecutor>) at startup. "
                                + "Fail-closed is the Java security-hardening default (Python falls back to "
                                + "local execution); to accept local fallback set "
                                + "STUDIO_DSL_SANDBOX_STRICT=false or "
                                + "-Dstudio.dsl.sandbox.strict=false");
            }
            LOG.log(
                    Level.WARNING,
                    "exec_env=sandbox but no sandbox executor configured; falling back to local execution");
            return resolveLocal(localExecMode, fallbackSubprocess);
        }
        return resolveLocal(localExecMode, fallbackSubprocess);
    }

    /**
     * Current sandbox executor (auto-install and tests).
     *
     * @return executor or null
     */
    static PythonCodeExecutor sandboxExecutor() {
        return sandboxExecutor;
    }

    /**
     * resolveLocal.
     *
     * @param localExecMode mode
     * @param fallbackSubprocess fallback
     * @return result
     */
    public static PythonCodeExecutor resolveLocal(
            String localExecMode, PythonCodeExecutor fallbackSubprocess) {
        String mode = localExecMode == null || localExecMode.isBlank()
                ? defaultLocalExecMode()
                : localExecMode.trim().toLowerCase();
        if ("inprocess".equals(mode)) {
            return new InprocessPythonCodeExecutor();
        }
        return fallbackSubprocess != null ? fallbackSubprocess : new SubprocessPythonCodeExecutor();
    }

    /**
     * When true (default), sandbox misconfiguration or non-timeout failures do not fall back to local
     * execution. Opt out via {@code STUDIO_DSL_SANDBOX_STRICT=false} or
     * {@code studio.dsl.sandbox.strict=false} (env wins; module convention, lets tests drive the
     * contract). The studio-runtime {@code ALLOW_LOCAL_CODE_EXEC=true} switch (agent-runtime dev
     * gate, used by local/PAAS dry runs) is honored too: it allows local fallback for
     * {@code exec_env=sandbox} nodes without a registered sandbox executor, matching the Python
     * runtime's trusted-intranet behavior.
     *
     * <p>Fail-closed is intentional security hardening: the Python oracle
     * ({@code agent_runtime/extension/workflow_node/flow_code.py:409-416}) logs a debug line and
     * falls back to local execution whenever the sandbox runner cannot be created, which would run
     * untrusted code on the host.
     *
     * @return strict mode enabled
     */
    public static boolean isSandboxStrict() {
        String explicit = readEnvOrProperty("STUDIO_DSL_SANDBOX_STRICT", "studio.dsl.sandbox.strict");
        if (!explicit.isBlank()) {
            return !"false".equalsIgnoreCase(explicit.trim()) && !"0".equals(explicit.trim());
        }
        String allowLocal = readEnvOrProperty("ALLOW_LOCAL_CODE_EXEC", "studio.dsl.allow-local-code-exec");
        if (!allowLocal.isBlank()) {
            String value = allowLocal.trim();
            return !"true".equalsIgnoreCase(value) && !"1".equals(value);
        }
        return true;
    }

    private static String readEnvOrProperty(String envKey, String propertyKey) {
        String value = System.getenv(envKey);
        if (value == null || value.isBlank()) {
            value = System.getProperty(propertyKey);
        }
        return value == null ? "" : value;
    }

    /**
     * Python settings.code_execution.local_exec_mode default is inprocess.
     *
     * @return result
     */
    public static String defaultLocalExecMode() {
        String env = System.getenv("LOCAL_CODE_EXEC_MODE");
        if (env == null || env.isBlank()) {
            env = System.getProperty("studio.dsl.code.local-exec-mode");
        }
        if (env == null || env.isBlank()) {
            return "inprocess";
        }
        return env.trim().toLowerCase();
    }

    /**
     * normalizeExecEnv.
     *
     * @param execEnv execEnv
     * @return local|sandbox
     */
    public static String normalizeExecEnv(String execEnv) {
        if (execEnv == null || execEnv.isBlank()) {
        return "local";
    }
        String env = execEnv.trim().toLowerCase();
        if ("local".equals(env) || "sandbox".equals(env)) {
            return env;
        }
        // Python: unsupported exec_env falls back to local
        return "local";
    }
}

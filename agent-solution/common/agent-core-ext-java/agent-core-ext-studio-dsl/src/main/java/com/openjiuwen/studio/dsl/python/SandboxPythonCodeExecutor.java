/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.python;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.sysop.config.ContainerScope;
import com.openjiuwen.core.sysop.result.ExecuteCodeData;
import com.openjiuwen.core.sysop.result.ExecuteCodeResult;
import com.openjiuwen.studio.dsl.contract.PythonCodeExecutor;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;

import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

/**
 * Sandbox code executor backed by agent-core-java {@code SysOperation} (Python
 * {@code SandboxCodeRunner} analogue).
 *
 * <p>The no-arg constructor preserves the fail-closed placeholder: it always reports that no sandbox
 * executor is configured. The {@link SandboxSettings} constructor runs code through the core sandbox
 * gateway. User code is wrapped exactly like {@link SubprocessPythonCodeExecutor}, so stdout is a JSON
 * object and captured prints travel on stderr ({@code function_log}).</p>
 *
 * @since 2026-08-25
 */
public final class SandboxPythonCodeExecutor implements PythonCodeExecutor {
    static final String NODE_TYPE = "jiuwen.code";
    static final long DEFAULT_CLIENT_GRACE_MILLIS = 5_000L;
    private static final long MIN_CLIENT_WAIT_MILLIS = 50L;
    private static final long CLIENT_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(10L);
    private static final int MAX_CLIENT_CACHE = 1024;
    private static final int ERROR_DETAIL_LIMIT = 500;
    private static final String UNCONFIGURED_MESSAGE =
            "exec_env=sandbox but no sandbox executor configured; set SECURITY_SANDBOX_SERVER (or "
                    + "studio.dsl.sandbox.server) to enable the built-in sandbox executor, or call "
                    + "SandboxPythonCodeExecutors.install(...) / PythonCodeRunners.setSandboxExecutor(...) "
                    + "at startup. Fail-closed is the Java security-hardening default; to accept local "
                    + "fallback set STUDIO_DSL_SANDBOX_STRICT=false or "
                    + "-Dstudio.dsl.sandbox.strict=false";

    private final SandboxSettings settings;
    private final long clientGraceMillis;
    private final Function<String, SandboxCodeClient> clientFactory;
    private final ConcurrentHashMap<String, SandboxCodeClient> clients = new ConcurrentHashMap<>();
    private final Object clientLock = new Object();

    /**
     * Fail-closed placeholder constructor.
     *
     * @since 2026-09-04
     */
    public SandboxPythonCodeExecutor() {
        this(null, null, DEFAULT_CLIENT_GRACE_MILLIS);
    }

    /**
     * Sandbox executor constructor.
     *
     * @param settings sandbox settings
     * @since 2026-10-30
     */
    public SandboxPythonCodeExecutor(SandboxSettings settings) {
        this(settings, null, DEFAULT_CLIENT_GRACE_MILLIS);
    }

    SandboxPythonCodeExecutor(SandboxSettings settings, Function<String, SandboxCodeClient> clientFactory) {
        this(settings, clientFactory, DEFAULT_CLIENT_GRACE_MILLIS);
    }

    SandboxPythonCodeExecutor(
            SandboxSettings settings, Function<String, SandboxCodeClient> clientFactory, long clientGraceMillis) {
        this.settings = settings;
        this.clientFactory = clientFactory;
        this.clientGraceMillis = Math.max(0L, clientGraceMillis);
    }

    @Override
    public PythonExecResult execute(PythonExecRequest request) throws NodeExecutionException {
        Objects.requireNonNull(request, "request");
        if (settings == null) {
            throw new NodeExecutionException(
                    request.nodeId(), NODE_TYPE, NodeCauseCode.NODE_CONFIG_INVALID, UNCONFIGURED_MESSAGE);
        }
        String wrapped = SubprocessPythonCodeExecutor.buildWrappedCode(request.script(), request.inputs());
        int timeoutSeconds = toTimeoutSeconds(request.timeoutMs());
        Map<String, String> environment = sandboxEnvironment(request, System::getenv);
        SandboxCodeClient client = clientFor(request.tenantId());
        CompletableFuture<ExecuteCodeResult> future;
        try {
            future = client.executeCode(wrapped, timeoutSeconds, environment);
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException
                | NullPointerException | BaseError exception) {
            throw error(request, NodeCauseCode.PYTHON_IO,
                    "sandbox invocation failed: " + describe(exception), exception);
        }
        return mapResult(request, await(request, future));
    }

    static Map<String, String> sandboxEnvironment(
            PythonExecRequest request, Function<String, String> envReader) {
        Map<String, String> environment = new LinkedHashMap<>();
        List<String> whitelist = request.envWhitelist();
        if (whitelist == null) {
            return environment;
        }
        for (String key : whitelist) {
            if (key == null || key.isBlank() || SubprocessPythonCodeExecutor.isSensitiveEnvKey(key)) {
                continue;
            }
            String value = envReader.apply(key);
            if (value != null) {
                environment.put(key, value);
            }
        }
        return environment;
    }

    static int toTimeoutSeconds(long timeoutMillis) {
        if (timeoutMillis <= 0L) {
            return 1;
        }
        long seconds = timeoutMillis / 1_000L + (timeoutMillis % 1_000L == 0L ? 0L : 1L);
        return seconds > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) seconds;
    }

    private SandboxCodeClient clientFor(String tenantId) {
        String identity = cacheIdentity(tenantId);
        SandboxCodeClient existing = clients.get(identity);
        if (existing != null) {
            return existing;
        }
        synchronized (clientLock) {
            SandboxCodeClient client = clients.get(identity);
            if (client != null) {
                return client;
            }
            client = clientFactory != null
                    ? clientFactory.apply(identity)
                    : SandboxOperationFactory.client(settings, identity);
            evictClientIfFull(identity);
            clients.put(identity, client);
            return client;
        }
    }

    private String cacheIdentity(String tenantId) {
        return settings.containerScope() == ContainerScope.SYSTEM
                ? ""
                : SandboxOperationFactory.identity(settings, tenantId);
    }

    private void evictClientIfFull(String identity) {
        if (clients.size() < MAX_CLIENT_CACHE) {
            return;
        }
        Iterator<String> keys = clients.keySet().iterator();
        while (keys.hasNext()) {
            if (!keys.next().equals(identity)) {
                keys.remove();
                return;
            }
        }
    }

    private ExecuteCodeResult await(
            PythonExecRequest request, CompletableFuture<ExecuteCodeResult> future) throws NodeExecutionException {
        long waitMillis = Math.max(MIN_CLIENT_WAIT_MILLIS, Math.max(0L, request.timeoutMs())) + clientGraceMillis;
        if (!awaitDone(future, waitMillis)) {
            future.cancel(true);
            if (Thread.currentThread().isInterrupted()) {
                throw error(request, NodeCauseCode.PYTHON_IO,
                        "Code execution interrupted", new InterruptedException("sandbox wait interrupted"));
            }
            throw error(request, NodeCauseCode.PYTHON_TIMEOUT,
                    "sandbox code exceeded timeoutMs=" + request.timeoutMs(),
                    new TimeoutException("sandbox code wait exceeded " + waitMillis + "ms"));
        }
        if (Thread.currentThread().isInterrupted()) {
            future.cancel(true);
            throw error(request, NodeCauseCode.PYTHON_IO,
                    "Code execution interrupted", new InterruptedException("sandbox wait interrupted"));
        }
        try {
            return future.join();
        } catch (CancellationException exception) {
            throw error(request, NodeCauseCode.PYTHON_IO, "sandbox execution cancelled", exception);
        } catch (CompletionException exception) {
            Throwable cause = exception.getCause() == null ? exception : exception.getCause();
            String detail = describe(cause);
            if (isTimeout(detail)) {
                throw error(request, NodeCauseCode.PYTHON_TIMEOUT,
                        "sandbox code exceeded timeoutMs=" + request.timeoutMs(), cause);
            }
            throw error(request, NodeCauseCode.PYTHON_IO, "sandbox execution failed: " + detail, cause);
        }
    }

    /**
     * Waits without clearing the interrupt flag, so cancellation stays visible to the caller.
     *
     * <p>{@link LockSupport#parkNanos(long)} returns when the thread is interrupted but does not
     * consume the flag, unlike {@link CompletableFuture#get(long, TimeUnit)} which throws
     * {@link InterruptedException} and clears it.</p>
     *
     * @param future future to wait for
     * @param waitMillis maximum wait
     * @return true when the future is done, false on timeout or interruption
     */
    private static boolean awaitDone(CompletableFuture<?> future, long waitMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
        while (!future.isDone()) {
            if (Thread.currentThread().isInterrupted()) {
                return false;
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0L) {
                return false;
            }
            LockSupport.parkNanos(Math.min(remaining, CLIENT_POLL_NANOS));
        }
        return true;
    }

    private static PythonExecResult mapResult(PythonExecRequest request, ExecuteCodeResult result)
            throws NodeExecutionException {
        if (result == null) {
            throw error(request, NodeCauseCode.PYTHON_IO, "sandbox returned no code result");
        }
        if (result.getCode() != 0) {
            String message = result.getMessage() == null ? "" : result.getMessage();
            if (isTimeout(message)) {
                throw error(request, NodeCauseCode.PYTHON_TIMEOUT,
                        "sandbox code exceeded timeoutMs=" + request.timeoutMs());
            }
            throw error(request, NodeCauseCode.PYTHON_IO, "sandbox code failed: " + message);
        }
        ExecuteCodeData data = result.getData();
        if (data == null) {
            throw error(request, NodeCauseCode.PYTHON_IO, "sandbox returned no code result");
        }
        int exitCode = data.getExitCode() == null ? 0 : data.getExitCode();
        String stdout = data.getStdout() == null ? "" : data.getStdout();
        String stderr = data.getStderr() == null ? "" : data.getStderr();
        if (exitCode == 124) {
            throw error(request, NodeCauseCode.PYTHON_TIMEOUT,
                    "sandbox code exceeded timeoutMs=" + request.timeoutMs());
        }
        if (exitCode != 0) {
            throw error(request, NodeCauseCode.PYTHON_NON_ZERO,
                    "exitCode=" + exitCode + ", stderr=" + truncate(stderr));
        }
        try {
            return new PythonExecResult(
                    SubprocessPythonCodeExecutor.parseJsonObject(stdout), stdout, stderr, exitCode);
        } catch (IOException exception) {
            throw error(request, NodeCauseCode.PYTHON_IO, exception.getMessage(), exception);
        }
    }

    private static boolean isTimeout(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("timeout") || lower.contains("timed out");
    }

    private static String describe(Throwable throwable) {
        Throwable cause = throwable;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return message == null || message.isBlank()
                ? cause.getClass().getSimpleName()
                : cause.getClass().getSimpleName() + ": " + message;
    }

    private static String truncate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= ERROR_DETAIL_LIMIT
                ? value
                : value.substring(0, ERROR_DETAIL_LIMIT) + "...";
    }

    private static NodeExecutionException error(
            PythonExecRequest request, NodeCauseCode code, String reason) {
        return new NodeExecutionException(request.nodeId(), NODE_TYPE, code, reason);
    }

    private static NodeExecutionException error(
            PythonExecRequest request, NodeCauseCode code, String reason, Throwable cause) {
        return new NodeExecutionException(request.nodeId(), NODE_TYPE, code, reason, cause);
    }
}

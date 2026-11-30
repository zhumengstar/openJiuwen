/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.adapter;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.graph.pregel.GraphInterrupt;
import com.openjiuwen.core.session.interaction.WorkflowInteraction;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.studio.dsl.auth.AuthHookException;
import com.openjiuwen.studio.dsl.exceptionrecovery.ExceptionProcessConfig;
import com.openjiuwen.studio.dsl.exceptionrecovery.ExceptionRecovery;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.flowexception.WorkflowAbortException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Logger;

/**
 * Shared invoke → userFields wrapping for Studio DSL nodes.
 *
 * <p>Preferred construction (Scheme A / agent-core-java style): subclass with
 * {@link #AbstractStudioNode(String, String)} — node id + IR type.
 *
 * <p>When IR {@code configs.exceptionProcess} is present (and the node type is not in
 * {@link ExceptionProcessConfig#NO_EXCEPTION_TYPES}), invoke is wrapped with wall-clock
 * {@code timeout} + {@code retryTimes} (Python {@code _do_invoke_with_exception_handle} /
 * H6). After retries are exhausted, {@code handleType} {@code defaultOutputs} /
 * {@code errorBranch} recoveries still apply.
 *
 * @since 2026-08-17
 */
public abstract class AbstractStudioNode extends WorkflowComponent {
    private static final Logger LOG = Logger.getLogger(AbstractStudioNode.class.getName());

    /**
     * Daemon pool for per-attempt wall-clock timeout (Python {@code asyncio.wait_for}).
     */
    private static final ExecutorService TIMEOUT_EXECUTOR =
            new ThreadPoolExecutor(
                    0,
                    Integer.MAX_VALUE,
                    60L,
                    TimeUnit.SECONDS,
                    new SynchronousQueue<>(),
                    r -> {
                        Thread t = new Thread(r, "studio-dsl-exception-timeout");
                        t.setDaemon(true);
                        t.setUncaughtExceptionHandler(
                                (th, e) ->
                                        LOG.severe(
                                                "Uncaught exception in timeout thread "
                                                        + th.getName()
                                                        + ": "
                                                        + e));
                        return t;
                    });

    /**
     * Exact sensitive key names (lowercase) — not substring match.
     *
     * <p>Includes {@code api-key} (IrModelMapping alias) and {@code token} /
     * {@code x-auth-token} (customer credential fields).
     */
    private static final Set<String> SENSITIVE_CONFIG_KEYS =
            Set.of(
                    "apikey",
                    "api_key",
                    "api-key",
                    "password",
                    "access_token",
                    "authorization",
                    "secret",
                    "client_secret",
                    "clientsecret",
                    "token",
                    "x-auth-token");

    /**
     * Stable node id (workflow vertex id).
     */
    protected final String nodeId;

    /**
     * Canonical IR type, e.g. {@code jiuwen.start}.
     */
    protected final String nodeType;

    private ExceptionProcessConfig exceptionProcess = ExceptionProcessConfig.none();

    /**
     * Configs the {@code exceptionProcess} binding was parsed from — the assembler re-binds with the
     * node-level {@code outputs} declaration after construction.
     */
    private Map<String, Object> exceptionProcessSource = Map.of();

    /**
     * Unredacted configs the node actually holds after parse/construct.
     */
    private Map<String, Object> heldExecutableConfigs = Map.of();

    /**
     * Public redacted projection of {@link #heldExecutableConfigs}.
     */
    private Map<String, Object> assembledConfigs = Map.of();

    /**
     * High-code / Scheme A constructor — same style as {@code new Start()} in agent-core-java.
     *
     * @param nodeId node id
     * @param nodeType canonical IR type
     */
    protected AbstractStudioNode(String nodeId, String nodeType) {
        this.nodeId = nodeId == null ? "" : nodeId;
        this.nodeType = nodeType == null ? "" : nodeType;
    }

    /**
     * Constructor that also binds {@code configs.exceptionProcess}.
     *
     * @param nodeId node id
     * @param nodeType canonical IR type
     * @param configs IR configs (nullable)
     */
    protected AbstractStudioNode(String nodeId, String nodeType, Map<String, Object> configs) {
        this(nodeId, nodeType);
        applyExceptionProcess(configs);
    }

    /**
     * Bind {@code configs.exceptionProcess} (call from {@code fromConfigs} / constructors).
     *
     * @param configs IR node configs
     */
    protected final void applyExceptionProcess(Map<String, Object> configs) {
        applyExceptionProcess(configs, null);
    }

    /**
     * Bind {@code configs.exceptionProcess} together with the node-level outputs declaration
     * (Python {@code _parse_exception_config(node)} schema base).
     *
     * @param configs IR node configs
     * @param nodeOutputs node-level {@code outputs} declaration (nullable)
     */
    public final void applyExceptionProcess(Map<String, Object> configs, Object nodeOutputs) {
        this.exceptionProcessSource = configs == null ? Map.of() : configs;
        this.exceptionProcess = ExceptionProcessConfig.parse(configs, nodeType, nodeOutputs);
        bindAssembledConfigs(configs);
    }

    /**
     * Re-bind {@code exceptionProcess} with the node-level {@code outputs} declaration (assembler
     * hook — Python {@code _parse_exception_config} reads {@code node.get("outputs")}). The
     * assembled configs projection is left untouched.
     *
     * @param nodeOutputs node-level {@code outputs} declaration (nullable)
     */
    public final void bindNodeOutputs(Object nodeOutputs) {
        this.exceptionProcess = ExceptionProcessConfig.parse(exceptionProcessSource, nodeType, nodeOutputs);
    }

    /**
     * Bind the configs this node actually holds after parse/construct, then refresh the redacted
     * public projection used for assembly fidelity.
     *
     * @param heldExecutable unredacted held configs (nullable)
     */
    public final void bindAssembledConfigs(Map<String, Object> heldExecutable) {
        this.heldExecutableConfigs = copyUnredacted(heldExecutable);
        refreshAssembledProjection();
    }

    /**
     * Rebuild {@link #assembledConfigs()} from {@link #executableConfigSource()}.
     */
    public final void refreshAssembledProjection() {
        assembledConfigs = projectConfigs(executableConfigSource());
    }

    /**
     * Source map for the public fidelity projection — override when the node holds a parsed view
     * distinct from the raw IR configs map (e.g. Message template fields).
     *
     * @return unredacted executable configs
     */
    protected Map<String, Object> executableConfigSource() {
        return heldExecutableConfigs;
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
     * nodeType.
     *
     * @return result
     */
    public String nodeType() {
        return nodeType;
    }

    /**
     * Bound exceptionProcess (for tests).
     *
     * @return config
     */
    public ExceptionProcessConfig exceptionProcess() {
        return exceptionProcess;
    }

    /**
     * Read-only assembled configs projection (secrets redacted).
     *
     * @return unmodifiable nested map
     */
    public final Map<String, Object> assembledConfigs() {
        return assembledConfigs;
    }

    /**
     * Deep-copy and redact sensitive keys for the public fidelity contract.
     *
     * @param configs executable or IR configs (nullable)
     * @return unmodifiable nested projection
     */
    public static Map<String, Object> projectConfigs(Map<String, Object> configs) {
        if (configs == null || configs.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(copyAndRedactMap(configs));
    }

    /**
     * Deep-copy configs without redacting sensitive keys.
     *
     * @param configs source configs (nullable)
     * @return unmodifiable unredacted copy
     */
    private static Map<String, Object> copyUnredacted(Map<String, Object> configs) {
        if (configs == null || configs.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(copyValueMap(configs, false));
    }

    /**
     * Deep-copy a map while redacting sensitive keys.
     *
     * @param raw source map
     * @return mutable redacted copy
     */
    private static Map<String, Object> copyAndRedactMap(Map<?, ?> raw) {
        return copyValueMap(raw, true);
    }

    /**
     * Deep-copy a map, optionally redacting sensitive keys.
     *
     * @param raw source map
     * @param redact whether to redact sensitive keys
     * @return mutable copied map
     */
    private static Map<String, Object> copyValueMap(Map<?, ?> raw, boolean redact) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : raw.entrySet()) {
            if (e.getKey() == null) {
                continue;
            }
            String key = String.valueOf(e.getKey());
            if (redact && isSensitiveKey(key)) {
                out.put(key, "<redacted>");
                continue;
            }
            out.put(key, copyValue(e.getValue(), redact));
        }
        return out;
    }

    /**
     * Deep-copy a config value (map/list leaf), optionally redacting nested maps.
     *
     * @param value source value
     * @param redact whether to redact sensitive keys in nested maps
     * @return copied value
     */
    private static Object copyValue(Object value, boolean redact) {
        if (value instanceof Map<?, ?> m) {
            return copyValueMap(m, redact);
        }
        if (value instanceof List<?> list) {
            List<Object> copied = new ArrayList<>(list.size());
            for (Object item : list) {
                copied.add(copyValue(item, redact));
            }
            return Collections.unmodifiableList(copied);
        }
        return value;
    }

    /**
     * Whether the config key is an exact sensitive credential field (case-insensitive).
     *
     * <p>Matches {@link #SENSITIVE_CONFIG_KEYS} only — not substring (so {@code max_tokens} stays).
     *
     * @param key config key
     * @return true when the key must be redacted
     */
    static boolean isSensitiveKey(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        return SENSITIVE_CONFIG_KEYS.contains(key.toLowerCase(Locale.ROOT));
    }

    @Override
    public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
        if (!exceptionProcess.appliesTimeoutRetry()) {
            return invokeOnceRecovering(inputs, session, context);
        }
        int maxAttempts = exceptionProcess.effectiveRetryTimes() + 1;
        RuntimeException lastFailure = null;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            try {
                return invokeOnceTimed(inputs, session, context);
            } catch (WorkflowAbortException e) {
                throw e;
            } catch (AuthHookException e) {
                // #406 M25: host-actionable auth config failures stay distinguishable — never
                // retried (deterministic) nor masked as a generic node failure.
                throw e;
            } catch (RuntimeException e) {
                // H6 / oracle single_component_debug_wrapper: except Exception (retry/recover).
                // 收窄为 RuntimeException——受检类型此前已包装。
                if (isGraphInterrupt(e)) {
                    throw e;
                }
                lastFailure = e;
            }
            // Python _do_invoke_retry: invokable.reset() before the next attempt.
            if (attempt < maxAttempts - 1) {
                resetForRetry();
            }
        }
        return recoverOrRethrow(lastFailure);
    }

    /**
     * Reset mutable node state between retry attempts (Python {@code invokable.reset()}).
     *
     * <p>Default is a no-op (Python base {@code Component.reset}). Override when the node
     * holds invoke-scoped mutable state (intent detection, sub-workflow status, etc.).
     */
    protected void resetForRetry() {
        // no-op — Python Component.reset default
    }

    /**
     * Single attempt with wall-clock timeout (Python {@code asyncio.wait_for}).
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return invoke map
     */
    private Object invokeOnceTimed(Object inputs, NodeSessionApi session, ModelContext context) {
        double timeoutSec = exceptionProcess.timeoutSeconds();
        if (timeoutSec < 0) {
            return invokeOnceBare(inputs, session, context);
        }
        Future<Object> future =
                TIMEOUT_EXECUTOR.submit(() -> invokeOnceBare(inputs, session, context));
        long timeoutMs =
                Math.max(
                        0L,
                        BigDecimal.valueOf(timeoutSec)
                                .multiply(BigDecimal.valueOf(1000L))
                                .setScale(0, RoundingMode.HALF_UP)
                                .longValue());
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            future.cancel(true);
            throw new NodeExecutionException(
                    nodeId,
                    nodeType,
                    NodeCauseCode.NODE_INVOKE_FAILED,
                    "node execution timed out after " + timeoutSec + "s",
                    te);
        } catch (InterruptedException ie) {
            future.cancel(true);
            throw new NodeExecutionException(
                    nodeId, nodeType, NodeCauseCode.NODE_INVOKE_FAILED, ie.getMessage(), ie);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause() == null ? ee : ee.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new NodeExecutionException(
                    nodeId, nodeType, NodeCauseCode.NODE_INVOKE_FAILED, cause.getMessage(), cause);
        }
    }

    /**
     * One bare {@link #doInvoke} without recovery (used inside retry / timeout loops).
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return invoke map
     */
    private Object invokeOnceBare(Object inputs, NodeSessionApi session, ModelContext context) {
        try {
            Map<String, Object> in = asMap(inputs);
            NodePayload out = doInvoke(in, session, context);
            return out.toInvokeMap();
        } catch (NodeExecutionException e) {
            throw e;
        } catch (WorkflowAbortException e) {
            throw e;
        } catch (AuthHookException e) {
            // #406 M25: same ruling as FlowApiEngine.invoke — surface the cause-specific
            // AuthHookException instead of wrapping it into a generic NODE_INVOKE_FAILED.
            throw e;
        } catch (RuntimeException e) {
            // H6 / oracle: wrap unexpected RuntimeException for timeout/retry/recover path.
            if (isGraphInterrupt(e)) {
                throw e;
            }
            throw new NodeExecutionException(
                    nodeId, nodeType, NodeCauseCode.NODE_INVOKE_FAILED, e.getMessage(), e);
        }
    }

    /**
     * Single attempt with recovery (no timeout / retry — exceptionProcess absent or disallowed).
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return invoke map
     */
    private Object invokeOnceRecovering(Object inputs, NodeSessionApi session, ModelContext context) {
        try {
            return invokeOnceBare(inputs, session, context);
        } catch (WorkflowAbortException e) {
            throw e;
        } catch (AuthHookException e) {
            // #406 M25: auth config failures bypass defaultOutputs/errorBranch recovery too —
            // the host must see the actionable guidance, not a recovered fallback.
            throw e;
        } catch (NodeExecutionException e) {
            return recoverOrRethrow(e);
        } catch (RuntimeException e) {
            // H6 / oracle: custom RuntimeException still enters defaultOutputs / errorBranch.
            if (isGraphInterrupt(e)) {
                throw e;
            }
            return recoverOrRethrow(e);
        }
    }

    /**
     * Apply defaultOutputs / errorBranch recovery, or rethrow.
     *
     * @param error last failure after retries
     * @return recovered invoke map
     */
    private Object recoverOrRethrow(RuntimeException error) {
        if (error == null) {
            throw new NodeExecutionException(
                    nodeId, nodeType, NodeCauseCode.NODE_INVOKE_FAILED, "node invoke failed", null);
        }
        Optional<Object> recovered = tryRecoverInvoke(error);
        if (recovered.isPresent()) {
            return recovered.get();
        }
        throw error;
    }

    /**
     * Attempt exceptionProcess recovery; empty means rethrow the original failure.
     *
     * @param error failure from invoke
     * @return recovered invoke map when recovery applies
     */
    private Optional<Object> tryRecoverInvoke(Throwable error) {
        return ExceptionRecovery.tryRecover(error, exceptionProcess)
                .map(fields -> NodePayload.userFields(fields).toInvokeMap());
    }

    /**
     * Whether the throwable chain is a graph interrupt wrapper.
     *
     * @param e throwable
     * @return true when interrupt
     */
    static boolean isGraphInterrupt(Throwable e) {
        Throwable cur = e;
        while (cur != null) {
            if (cur instanceof GraphInterrupt) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    /**
     * Node-specific invoke body.
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return result payload
     */
    protected abstract NodePayload doInvoke(
            Map<String, Object> inputs, NodeSessionApi session, ModelContext context);

    /**
     * asMap.
     *
     * @param inputs inputs
     * @return result
     */
    @SuppressWarnings("unchecked")
    protected static Map<String, Object> asMap(Object inputs) {
        if (inputs == null) {
            return new LinkedHashMap<>();
        }
        if (inputs instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return new LinkedHashMap<>(Map.of("value", inputs));
    }

    /**
     * userFieldsOf.
     *
     * @param inputs inputs
     * @return result
     */
    protected static Map<String, Object> userFieldsOf(Map<String, Object> inputs) {
        Object uf = inputs.get("userFields");
        if (uf instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return new LinkedHashMap<>(inputs);
    }
}

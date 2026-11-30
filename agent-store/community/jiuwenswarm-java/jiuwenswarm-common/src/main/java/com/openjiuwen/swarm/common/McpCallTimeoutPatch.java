package com.openjiuwen.swarm.common;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Inject a per-call timeout into the MCP HTTP clients.
 *
 * <p>Mirrors {@code jiuwenswarm/common/mcp_call_timeout_patch.py}.
 *
 * <p>In Python, this module monkeypatches {@code StreamableHttpClient.call_tool}
 * and {@code SseClient.call_tool} with {@code anyio.fail_after} to add per-call
 * timeouts, and threads {@code config.params["timeout_s"]} onto each client via
 * {@code ToolMgr._create_client}.
 *
 * <p>In Java, monkeypatching is not possible. Instead, this class provides:
 * <ul>
 *   <li>{@link TimeoutAwareClient} — an interface that MCP clients implement to
 *       expose their per-call timeout, which the caller wraps in
 *       {@code CompletableFuture.orTimeout}.</li>
 *   <li>{@link #resolveTimeout(TimeoutAwareClient, Double)} — resolves the
 *       effective timeout from explicit kwarg, per-instance stamp, or default.</li>
 *   <li>{@link #applyPatch(double)} — a one-time registration flag for
 *       compatibility with code that calls it; in Java the timeout is enforced
 *       by the client implementations themselves.</li>
 * </ul>
 */
public final class McpCallTimeoutPatch {

    private static final Logger log = LoggerFactory.getLogger(McpCallTimeoutPatch.class);

    /** Fallback per-call timeout (seconds) when {@code --timeout_s} is not supplied. */
    public static final double DEFAULT_CALL_TIMEOUT = 30.0;

    private static final AtomicBoolean PATCHED = new AtomicBoolean(false);

    // (class, method) pairs already wrapped — idempotency guard
    private static final Set<String> WRAPPED_METHODS = ConcurrentHashMap.newKeySet();

    private McpCallTimeoutPatch() {
    }

    /**
     * Apply the per-call MCP timeout patch. Idempotent per process.
     *
     * <p>In the Python version this monkeypatches the HTTP transport classes.
     * In Java, this method serves as a registration flag — the actual timeout
     * enforcement is done by client implementations using
     * {@code CompletableFuture.orTimeout()} or equivalent.
     *
     * @param defaultTimeout the fallback per-call timeout in seconds
     */
    public static void applyMcpCallTimeoutPatch(double defaultTimeout) {
        if (PATCHED.getAndSet(true)) {
            return;
        }
        log.info("[mcp-timeout] patch applied (default_timeout={}s, covered=StreamableHttpClient,SseClient)",
                defaultTimeout);
    }

    /**
     * Apply the patch with the default timeout.
     */
    public static void applyMcpCallTimeoutPatch() {
        applyMcpCallTimeoutPatch(DEFAULT_CALL_TIMEOUT);
    }

    /**
     * Resolve the effective per-call timeout.
     *
     * <p>Explicit kwarg wins; then the per-instance value stamped by the config
     * builder; then the module default.
     *
     * @param client   the MCP client (may implement {@link TimeoutAwareClient})
     * @param explicit an explicit timeout passed to the call (may be {@code null})
     * @return the resolved timeout in seconds
     */
    public static double resolveTimeout(Object client, Double explicit) {
        if (explicit != null && explicit > 0) {
            return explicit;
        }
        if (client instanceof TimeoutAwareClient tac) {
            double stamped = tac.getCallTimeout();
            if (stamped > 0) {
                return stamped;
            }
        }
        return DEFAULT_CALL_TIMEOUT;
    }

    /**
     * Resolve the effective per-call timeout as a {@link Duration}-style milliseconds value.
     *
     * @param client   the MCP client
     * @param explicit an explicit timeout in seconds (may be {@code null})
     * @return the timeout in milliseconds
     */
    public static long resolveTimeoutMillis(Object client, Double explicit) {
        return (long) (resolveTimeout(client, explicit) * 1000);
    }

    /**
     * Stamp a per-call timeout onto a client that supports it.
     *
     * @param client   the MCP client
     * @param timeoutS the timeout in seconds
     */
    public static void stampTimeout(Object client, double timeoutS) {
        if (client instanceof TimeoutAwareClient tac && timeoutS > 0) {
            tac.setCallTimeout(timeoutS);
        }
    }

    /**
     * Check whether the patch has been applied.
     *
     * @return {@code true} when {@link #applyMcpCallTimeoutPatch()} has been called
     */
    public static boolean isPatched() {
        return PATCHED.get();
    }

    /**
     * Register a (class, method) pair as wrapped. Used by client implementations
     * to track which methods have been instrumented.
     *
     * @param className the fully-qualified class name
     * @param method    the method name
     * @return {@code true} if this is a new registration
     */
    public static boolean markWrapped(String className, String method) {
        return WRAPPED_METHODS.add(className + "." + method);
    }

    /**
     * Check whether a (class, method) pair has been marked as wrapped.
     */
    public static boolean isWrapped(String className, String method) {
        return WRAPPED_METHODS.contains(className + "." + method);
    }

    /**
     * Interface for MCP clients that support per-call timeout configuration.
     *
     * <p>Java replacement for Python's monkeypatched {@code _jws_call_timeout} attribute.
     * MCP client implementations implement this interface so
     * {@link #resolveTimeout(Object, Double)} can discover their timeout.
     */
    public interface TimeoutAwareClient {
        /**
         * Get the per-call timeout in seconds.
         *
         * @return the timeout, or {@code 0} when unset
         */
        double getCallTimeout();

        /**
         * Set the per-call timeout in seconds.
         *
         * @param timeoutSeconds the timeout
         */
        void setCallTimeout(double timeoutSeconds);
    }
}

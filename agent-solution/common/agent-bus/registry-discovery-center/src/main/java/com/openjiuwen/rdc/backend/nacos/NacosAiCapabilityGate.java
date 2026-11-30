/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import com.alibaba.nacos.api.ai.AiService;
import com.alibaba.nacos.api.ai.constant.AiConstants;
import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.exception.runtime.NacosRuntimeException;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Startup fail-fast probe for {@code SERVER_AGENT_REGISTRY} (FEAT-048 L2
 * §3.5/§6.4, moved up from agent-registry-nacos). Probes the official
 * {@link AiService} so the Nacos client's {@code checkServerAbilityOrThrow}
 * runs before the backend accepts registrations; bounded so SDK internal
 * retries cannot leave the process hanging.
 *
 * @since 0.1.0 (2026)
 */
public final class NacosAiCapabilityGate {
    /**
     * Probe agent name; a missing probe card means the ability already negotiated.
     */
    static final String PROBE_AGENT_NAME = "openjiuwen-registry-capability-probe";

    /**
     * Default bound for the startup capability probe.
     */
    static final Duration DEFAULT_PROBE_TIMEOUT = Duration.ofSeconds(15);

    private static final String GATE_HINT =
            "Check: Nacos 3.x (baseline 3.2.4), nacos.extension.ai.enabled=true, "
                    + "SERVER_AGENT_REGISTRY capability negotiation";

    private NacosAiCapabilityGate() {
        throw new AssertionError("utility class");
    }

    /**
     * Enforces the ability when {@code required} is true.
     *
     * @param aiService official Nacos AI client
     * @param required the {@code require-ai-capability} flag
     */
    public static void enforce(AiService aiService, boolean required) {
        enforce(aiService, required, DEFAULT_PROBE_TIMEOUT);
    }

    /**
     * Enforces the ability with an explicit probe timeout.
     *
     * @param aiService official Nacos AI client
     * @param required the {@code require-ai-capability} flag
     * @param probeTimeout maximum wait for {@code getAgentCard}; must be positive
     */
    public static void enforce(AiService aiService, boolean required, Duration probeTimeout) {
        if (!required) {
            return;
        }
        if (probeTimeout == null || probeTimeout.isZero() || probeTimeout.isNegative()) {
            throw new IllegalArgumentException("probeTimeout must be positive");
        }
        try {
            CompletableFuture.runAsync(() -> probeAgentCard(aiService))
                    .orTimeout(probeTimeout.toMillis(), TimeUnit.MILLISECONDS)
                    .join();
        } catch (CompletionException ex) {
            throw unwrapProbeFailure(ex, probeTimeout);
        }
    }

    private static void probeAgentCard(AiService aiService) {
        try {
            aiService.getAgentCard(PROBE_AGENT_NAME, "", AiConstants.A2a.A2A_ENDPOINT_TYPE_SERVICE);
        } catch (NacosException | NacosRuntimeException ex) {
            if (isNotFound(ex)) {
                return;
            }
            throw new IllegalStateException(
                    "SERVER_AGENT_REGISTRY capability probe failed (" + ex.getMessage() + "). " + GATE_HINT, ex);
        }
    }

    private static IllegalStateException unwrapProbeFailure(CompletionException ex, Duration probeTimeout) {
        Throwable cause = ex.getCause();
        if (cause instanceof TimeoutException) {
            return new IllegalStateException(
                    "SERVER_AGENT_REGISTRY capability probe timed out after " + probeTimeout.toSeconds()
                            + "s waiting for Nacos (server unreachable or protocol mismatch). " + GATE_HINT,
                    cause);
        }
        if (cause instanceof IllegalStateException illegalState) {
            return illegalState;
        }
        if (cause instanceof RuntimeException runtime) {
            throw runtime;
        }
        Throwable root = cause;
        if (root == null) {
            root = ex;
        }
        String detail = cause == null ? null : cause.getMessage();
        return new IllegalStateException(
                "SERVER_AGENT_REGISTRY capability probe failed (" + detail + "). " + GATE_HINT, root);
    }

    /**
     * Returns whether the throwable chain represents a Nacos NOT_FOUND.
     *
     * @param ex failure from the capability probe
     * @return {@code true} when NOT_FOUND is present in the cause chain
     */
    static boolean isNotFound(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof NacosException nacosException
                    && nacosException.getErrCode() == NacosException.NOT_FOUND) {
                return true;
            }
            if (cursor instanceof NacosRuntimeException runtimeException
                    && runtimeException.getErrCode() == NacosException.NOT_FOUND) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;

/**
 * Retries a model call that failed before any response arrived because the HTTP connection was already dead.
 *
 * <p>The JDK HTTP client reuses pooled keep-alive connections. When the server or a gateway closed such a
 * connection while it sat idle, the next request on it fails with {@code HTTP/1.1 header parser received no
 * bytes}: nothing was sent back, so nothing was streamed and the call can safely be made again. The core
 * error classifier does not recognise that message (its truncation keywords are "premature eof" and "bytes
 * received"), falls back to a non-retryable temporary error, and the whole run fails on one dropped
 * connection. This rail uses the core rail retry channel ({@code onModelException} + {@code requestRetry}) to retry
 * such failures a bounded number of times. Only failures known to happen before the first response byte are retried:
 * the message above, or a transport failure the core tags as happening at {@code send_request}. Timeouts and
 * failures after the response started are left alone.</p>
 *
 * @since 0.1.3
 */
public class TransientModelRetryRail extends AgentRail {
    /** Callback priority (higher runs first): after rails that inspect or relabel model errors. */
    public static final int PRIORITY = 5;

    /** Retries per model call. */
    public static final int MAX_RETRIES = 2;

    private static final double BASE_DELAY_SECONDS = 1.0D;

    private static final int MAX_CAUSE_DEPTH = 16;

    private static final List<String> PRE_RESPONSE_MARKERS = List.of(
            "header parser received no bytes", "transport failure at send_request");

    private static final Logger LOGGER = LoggerFactory.getLogger(TransientModelRetryRail.class);

    /**
     * Creates the rail.
     */
    public TransientModelRetryRail() {
        setPriority(PRIORITY);
    }

    /**
     * Model call failed: requests a retry when the failure happened before any response arrived.
     *
     * @param ctx callback context
     */
    @Override
    public void onModelException(AgentCallbackContext ctx) {
        Throwable failure = ctx.getException();
        if (failure == null || Thread.currentThread().isInterrupted() || ctx.getRetryAttempt() >= MAX_RETRIES
                || !isPreResponseTransportFailure(failure)) {
            return;
        }
        double delay = BASE_DELAY_SECONDS * (ctx.getRetryAttempt() + 1);
        LOGGER.warn("model call failed before any response ({}); retry {}/{} in {}s", summary(failure),
                ctx.getRetryAttempt() + 1, MAX_RETRIES, delay);
        ctx.requestRetry(delay);
    }

    /**
     * Whether the failure is a transport failure that happened before the first response byte.
     *
     * @param failure model call failure
     * @return true when retrying cannot duplicate streamed output
     */
    static boolean isPreResponseTransportFailure(final Throwable failure) {
        boolean isPreResponse = false;
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            String message = current.getMessage() == null ? "" : current.getMessage().toLowerCase(Locale.ROOT);
            if (current instanceof java.util.concurrent.CancellationException
                    || current instanceof InterruptedException || message.contains("interrupted")
                    || message.contains("timeout") || message.contains("timed out")) {
                // cancellation and timeouts are never retried here (a timeout retry doubles the wait)
                return false;
            }
            isPreResponse |= PRE_RESPONSE_MARKERS.stream().anyMatch(message::contains);
            current = current.getCause() == current ? null : current.getCause();
        }
        return isPreResponse;
    }

    private static String summary(final Throwable failure) {
        String message = String.valueOf(failure.getMessage());
        return message.length() > 200 ? message.substring(0, 200) + "..." : message;
    }
}

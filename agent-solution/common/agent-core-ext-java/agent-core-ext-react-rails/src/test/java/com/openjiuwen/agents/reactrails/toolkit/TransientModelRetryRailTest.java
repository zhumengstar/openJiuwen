/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.RetryRequest;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.concurrent.CancellationException;

/**
 * TransientModelRetryRail: retries only failures that happened before any response byte.
 */
class TransientModelRetryRailTest {
    private final TransientModelRetryRail rail = new TransientModelRetryRail();

    @Test
    void deadPooledConnectionRequestsRetryWithGrowingDelay() {
        AgentCallbackContext first = failedCall(wrapped(new IOException("HTTP/1.1 header parser received no bytes")),
                0);
        AgentCallbackContext second = failedCall(wrapped(new IOException("HTTP/1.1 header parser received no bytes")),
                1);

        rail.onModelException(first);
        rail.onModelException(second);

        RetryRequest firstRetry = first.consumeRetryRequest();
        RetryRequest secondRetry = second.consumeRetryRequest();
        assertThat(firstRetry).isNotNull();
        assertThat(firstRetry.getDelaySeconds()).isEqualTo(1.0D);
        assertThat(secondRetry).isNotNull();
        assertThat(secondRetry.getDelaySeconds()).isEqualTo(2.0D);
    }

    @Test
    void transportFailureAtSendRequestIsRetried() {
        AgentCallbackContext ctx = failedCall(new IllegalStateException(
                "model call failed, reason: transport failure at send_request: IOException: Connection reset"), 0);

        rail.onModelException(ctx);

        assertThat(ctx.consumeRetryRequest()).isNotNull();
    }

    @Test
    void budgetExhaustedIsNotRetried() {
        AgentCallbackContext ctx = failedCall(wrapped(new IOException("HTTP/1.1 header parser received no bytes")),
                TransientModelRetryRail.MAX_RETRIES);

        rail.onModelException(ctx);

        assertThat(ctx.consumeRetryRequest()).isNull();
    }

    @Test
    void timeoutsAndCancellationAreNotRetried() {
        AgentCallbackContext timeout = failedCall(new IllegalStateException(
                "model call failed, reason: transport failure at send_request: HttpConnectTimeoutException: "
                        + "HTTP connect timed out"), 0);
        AgentCallbackContext interrupted = failedCall(new IllegalStateException(
                "model call failed, reason: transport failure at send_request: InterruptedException"), 0);
        IllegalStateException cancelled = new IllegalStateException("transport failure at send_request",
                new CancellationException("model stream interrupted"));
        AgentCallbackContext cancelledCtx = failedCall(cancelled, 0);

        rail.onModelException(timeout);
        rail.onModelException(interrupted);
        rail.onModelException(cancelledCtx);

        assertThat(timeout.consumeRetryRequest()).isNull();
        assertThat(interrupted.consumeRetryRequest()).isNull();
        assertThat(cancelledCtx.consumeRetryRequest()).isNull();
    }

    @Test
    void otherModelErrorsAreNotRetried() {
        AgentCallbackContext ctx = failedCall(new IllegalStateException("model call failed, status 400: bad request"),
                0);

        rail.onModelException(ctx);

        assertThat(ctx.consumeRetryRequest()).isNull();
    }

    private static Exception wrapped(final IOException cause) {
        return new IllegalStateException("model call failed, reason: " + cause.getMessage(), cause);
    }

    private static AgentCallbackContext failedCall(final Exception failure, final int attempt) {
        AgentCallbackContext ctx = AgentCallbackContext.builder().build();
        ctx.setException(failure);
        ctx.setRetryAttempt(attempt);
        return ctx;
    }
}

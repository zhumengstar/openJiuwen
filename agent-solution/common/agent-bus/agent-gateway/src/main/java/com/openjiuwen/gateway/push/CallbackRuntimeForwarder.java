/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.push;

import com.openjiuwen.gateway.governance.GovernanceException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Callback forwarding transport for the push-notification proxy (FEAT-011 L2
 * §4.8). Plain JDK HttpClient (no a2a-java SDK dependency): POST the
 * notification body verbatim to the caller runtime's same-path callback
 * endpoint, forward the sender credential (D5'=a known boundary — the RT
 * receiver's binding check is the backstop) and the notification id header,
 * and return the runtime's HTTP status + body untouched.
 *
 * <p>Stateless by design: no retry, no queueing, no persistence — a transport
 * failure surfaces as 502 FORWARD_FAILED and the RT receiver's notificationId
 * idempotency is the caller-side compensation.
 *
 * @since 0.2.0
 */
@Component
public class CallbackRuntimeForwarder {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);

    private final HttpClient httpClient;
    private final Duration forwardTimeout;

    /**
     * Construct.
     *
     * @param forwardTimeoutMs synchronous forward timeout
     *                         ({@code gateway.push.callback-forward-timeout-ms}, default 30000)
     */
    public CallbackRuntimeForwarder(
            @Value("${gateway.push.callback-forward-timeout-ms:30000}") long forwardTimeoutMs) {
        this.httpClient = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
        this.forwardTimeout = Duration.ofMillis(forwardTimeoutMs);
    }

    /**
     * Forward a push notification to the caller runtime's callback endpoint.
     *
     * @param url            target callback endpoint (route-chain resolved endpoint +
     *                       the same path the gateway received)
     * @param authorization  sender credential to relay (may be absent)
     * @param notificationId notification id header to relay (may be absent)
     * @param body           notification body (forwarded verbatim — no rewrite)
     * @return the runtime's HTTP status + body (passthrough, incl. 404/409 binding answers)
     * @throws GovernanceException 502 {@code FORWARD_FAILED} on any transport
     *             failure (connect / IO / timeout); no retry, no queueing
     */
    public ForwardResult forward(String url, String authorization, String notificationId, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .timeout(forwardTimeout)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (authorization != null && !authorization.isBlank()) {
            request.header("Authorization", authorization);
        }
        if (notificationId != null && !notificationId.isBlank()) {
            request.header("X-A2A-Notification-Id", notificationId);
        }
        try {
            HttpResponse<String> response = httpClient.send(request.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new ForwardResult(response.statusCode(), response.body());
        } catch (IOException | InterruptedException ex) {
            throw new GovernanceException(HttpStatus.BAD_GATEWAY, "FORWARD_FAILED",
                    "Callback forward to the caller runtime failed", ex);
        }
    }

    /**
     * Passthrough answer from the caller runtime.
     *
     * @param statusCode runtime HTTP status (forwarded untouched)
     * @param body       runtime response body (forwarded untouched)
     */
    public record ForwardResult(int statusCode, String body) {
    }
}

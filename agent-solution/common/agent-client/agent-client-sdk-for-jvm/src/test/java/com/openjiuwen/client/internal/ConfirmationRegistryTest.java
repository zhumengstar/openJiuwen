/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.client.api.ToolConfirmation;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 确认上下文表测试。
 *
 * @since 2026-09-17
 */
class ConfirmationRegistryTest {
    private final ConfirmationRegistry registry = new ConfirmationRegistry();

    @Test
    void registersOncePerInvocationAndToolCall() {
        assertTrue(registry.register("inv-a", Confirmations.sample("call_1")));
        assertFalse(registry.register("inv-a", Confirmations.sample("call_1")));
        assertTrue(registry.register("inv-b", Confirmations.sample("call_1")), "other invocation is isolated");
        assertTrue(registry.register("inv-a", Confirmations.sample("call_2")));

        assertEquals(List.of("call_1", "call_2"), ids(registry.pending("inv-a")));
        assertEquals(List.of("call_1"), ids(registry.pending("inv-b")));
    }

    @Test
    void onlyOneClaimantWins() throws Exception {
        registry.register("inv-a", Confirmations.sample("call_1"));
        int racers = 16;
        ExecutorService pool = new ThreadPoolExecutor(racers, racers, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < racers; i++) {
                PendingConfirmation.Claimant who = (i % 2 == 0)
                        ? PendingConfirmation.Claimant.USER : PendingConfirmation.Claimant.TIMEOUT;
                futures.add(pool.submit(() -> {
                    start.await();
                    registry.claim("inv-a", "call_1", who).ifPresent(p -> winners.incrementAndGet());
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, winners.get());
        PendingConfirmation p = registry.find("inv-a", "call_1").orElseThrow();
        assertEquals(PendingConfirmation.State.SUBMITTED, p.state());
        assertTrue(registry.pending("inv-a").isEmpty());
    }

    @Test
    void closingKeepsAnsweredAndClosesPending() {
        registry.register("inv-a", Confirmations.sample("call_1"));
        registry.register("inv-a", Confirmations.sample("call_2"));
        registry.register("inv-b", Confirmations.sample("call_1"));
        registry.claim("inv-a", "call_1", PendingConfirmation.Claimant.USER);

        registry.closeInvocation("inv-a");

        assertEquals(PendingConfirmation.State.SUBMITTED, registry.find("inv-a", "call_1").orElseThrow().state());
        assertEquals(PendingConfirmation.State.CLOSED, registry.find("inv-a", "call_2").orElseThrow().state());
        assertFalse(registry.hasPending("inv-a"));
        assertTrue(registry.hasPending("inv-b"));
        assertTrue(registry.claim("inv-a", "call_2", PendingConfirmation.Claimant.TIMEOUT).isEmpty());
    }

    @Test
    void closeAllStopsFurtherRegistration() {
        registry.register("inv-a", Confirmations.sample("call_1"));
        registry.closeAll();
        assertTrue(registry.isClosed());
        assertEquals(PendingConfirmation.State.CLOSED, registry.find("inv-a", "call_1").orElseThrow().state());
        assertFalse(registry.register("inv-b", Confirmations.sample("call_1")));
    }

    @Test
    void retiredInvocationsAreEventuallyForgotten() {
        registry.register("inv-0", Confirmations.sample("call_1"));
        for (int i = 0; i <= ConfirmationRegistry.MAX_RETIRED_INVOCATIONS; i++) {
            registry.register("inv-" + i, Confirmations.sample("call_1"));
            registry.closeInvocation("inv-" + i);
        }
        assertTrue(registry.find("inv-0", "call_1").isEmpty());
        assertTrue(registry.find("inv-" + ConfirmationRegistry.MAX_RETIRED_INVOCATIONS, "call_1").isPresent());
    }

    @Test
    void submittedConfirmationIsOnlyReopenedOnEvidence() {
        registry.register("inv-a", Confirmations.sample("call_1"));
        PendingConfirmation submitted =
                registry.claim("inv-a", "call_1", PendingConfirmation.Claimant.USER).orElseThrow();

        assertTrue(registry.isAwaitingResult("inv-a", "call_1"));
        assertFalse(registry.register("inv-a", Confirmations.sample("call_1")), "stale duplicate is ignored");

        submitted.markSubmitFailed();
        assertTrue(registry.register("inv-a", Confirmations.sample("call_1")), "failed submission reopens");
        PendingConfirmation reopened = registry.find("inv-a", "call_1").orElseThrow();
        assertEquals(PendingConfirmation.State.PENDING, reopened.state());
        assertFalse(registry.reopen(submitted, Confirmations.sample("call_1")), "already replaced");
    }

    @Test
    void progressAfterSubmissionAllowsTheSameCallToBeAskedAgain() {
        registry.register("inv-a", Confirmations.sample("call_1"));
        PendingConfirmation submitted =
                registry.claim("inv-a", "call_1", PendingConfirmation.Claimant.USER).orElseThrow();
        registry.markProgress("inv-a", "call_1");
        assertEquals(PendingConfirmation.State.SUBMITTED, submitted.state(), "excluded call is not advanced");

        registry.markProgress("inv-a", null);
        assertEquals(PendingConfirmation.State.ANSWERED, submitted.state());
        assertTrue(registry.register("inv-a", Confirmations.sample("call_1")));
        assertEquals(List.of("call_1"), ids(registry.pending("inv-a")));
    }

    @Test
    void reopenReplacesOnlyTheSubmittedContext() {
        registry.register("inv-a", Confirmations.sample("call_1"));
        PendingConfirmation submitted =
                registry.claim("inv-a", "call_1", PendingConfirmation.Claimant.TIMEOUT).orElseThrow();
        assertTrue(registry.reopen(submitted, Confirmations.sample("call_1")));
        assertFalse(registry.reopen(submitted, Confirmations.sample("call_1")));
        registry.closeAll();
        assertFalse(registry.register("inv-a", Confirmations.sample("call_1")));
    }

    private static List<String> ids(List<ToolConfirmation> confirmations) {
        return confirmations.stream().map(ToolConfirmation::toolCallId).toList();
    }
}

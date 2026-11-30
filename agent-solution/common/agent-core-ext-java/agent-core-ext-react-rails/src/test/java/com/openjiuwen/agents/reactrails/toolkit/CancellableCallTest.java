/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * CancellableCall: results pass through, cancellation returns early, failures propagate.
 */
class CancellableCallTest {
    @Test
    void awaitReturnsResultWhenNotCancelled() {
        assertThat(CancellableCall.await(() -> "done", () -> false, Duration.ofMillis(20))).contains("done");
    }

    @Test
    void awaitReturnsEarlyOnceCancelled() {
        AtomicBoolean cancelled = new AtomicBoolean();
        long start = System.nanoTime();

        CompletableFuture.runAsync(() -> cancelled.set(true),
                CompletableFuture.delayedExecutor(150, TimeUnit.MILLISECONDS));
        var result = CancellableCall.await(() -> {
            sleep(5_000);
            return "late";
        }, cancelled::get, Duration.ofMillis(20));

        assertThat(result).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
    }

    @Test
    void awaitPropagatesRuntimeFailures() {
        assertThatThrownBy(() -> CancellableCall.await(() -> {
            throw new IllegalArgumentException("bad input");
        }, () -> false, Duration.ofMillis(20))).isInstanceOf(IllegalArgumentException.class).hasMessage("bad input");
    }

    private static void sleep(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            throw new IllegalStateException("interrupted", ex);
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 确认超时计时器测试。
 *
 * @since 2026-09-17
 */
class ConfirmationTimerTest {
    private static final Duration SHORT = Duration.ofMillis(50);

    @Test
    void disabledTimerNeverSchedules() {
        try (ConfirmationTimer timer = new ConfirmationTimer(null)) {
            assertFalse(timer.enabled());
            assertFalse(timer.schedule("inv", "call_1", () -> {
                throw new AssertionError("must not run");
            }));
        }
    }

    @Test
    void firesAfterTimeout() throws Exception {
        try (ConfirmationTimer timer = new ConfirmationTimer(SHORT)) {
            CountDownLatch fired = new CountDownLatch(1);
            assertTrue(timer.schedule("inv", "call_1", fired::countDown));
            assertTrue(fired.await(2, TimeUnit.SECONDS));
            assertEquals(0, timer.pendingCount());
        }
    }

    @Test
    void cancelledTimersDoNotFire() throws Exception {
        AtomicInteger fired = new AtomicInteger();
        try (ConfirmationTimer timer = new ConfirmationTimer(SHORT)) {
            timer.schedule("inv-a", "call_1", fired::incrementAndGet);
            timer.schedule("inv-a", "call_2", fired::incrementAndGet);
            timer.schedule("inv-b", "call_1", fired::incrementAndGet);
            timer.cancel("inv-a", "call_1");
            timer.cancelInvocation("inv-b");
            assertEquals(1, timer.pendingCount());
            CountDownLatch sentinel = new CountDownLatch(1);
            timer.schedule("inv-c", "call_1", sentinel::countDown);
            assertTrue(sentinel.await(2, TimeUnit.SECONDS));
        }
        assertEquals(1, fired.get(), "only inv-a/call_2 fires");
    }

    @Test
    void everyConfirmationIsTimedWithoutCapacityLimit() throws Exception {
        int count = 5000;
        CountDownLatch fired = new CountDownLatch(count);
        try (ConfirmationTimer timer = new ConfirmationTimer(SHORT)) {
            for (int i = 0; i < count; i++) {
                assertTrue(timer.schedule("inv-" + i, "call_1", fired::countDown));
            }
            assertTrue(fired.await(10, TimeUnit.SECONDS));
            assertEquals(0, timer.pendingCount());
        }
    }

    @Test
    void closedTimerDoesNotFire() throws Exception {
        AtomicInteger fired = new AtomicInteger();
        ConfirmationTimer timer = new ConfirmationTimer(SHORT);
        timer.schedule("inv", "call_1", fired::incrementAndGet);
        timer.close();
        assertFalse(timer.schedule("inv", "call_2", fired::incrementAndGet));
        TimeUnit.MILLISECONDS.sleep(SHORT.toMillis() * 3);
        assertEquals(0, fired.get());
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubThreadFactory;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A waiting publisher stops independent readers but lets inherited work finish, and shutdown keeps
 * the ownership boundary until that work completes.
 *
 * @since 2026-10-23
 */
class SkillPublicationCoordinatorTest {
    @Test
    void inheritedReadersAndCrossThreadReleaseProtectWholeInvocation() throws Exception {
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        coordinator.markReady();
        var parent = coordinator.acquireUsage();
        var child = parent.retain();
        CompletableFuture<Void> releasing = CompletableFuture.runAsync(() -> {
            parent.close();
            parent.close();
        });
        releasing.get(2, TimeUnit.SECONDS);
        assertTrue(coordinator.awaitPublication(Duration.ZERO).isEmpty());
        var grandchild = child.retain();
        child.close();
        assertTrue(coordinator.awaitPublication(Duration.ZERO).isEmpty());
        CompletableFuture.runAsync(grandchild::close).get(2, TimeUnit.SECONDS);
        try (var permit = coordinator.awaitPublication(Duration.ofSeconds(2)).orElseThrow()) {
            assertThrows(TimeoutException.class, () -> coordinator.acquireUsage(Duration.ZERO));
        }
        try (var usage = coordinator.acquireUsage(Duration.ZERO)) {
            assertThrows(IllegalStateException.class, parent::retain);
        }
    }

    @Test
    void waitingPublisherStopsReadersButInheritedWorkFinishes() throws Exception {
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        coordinator.markReady();
        var initial = coordinator.acquireUsage();
        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> completion = new CompletableFuture<>();
        Thread publisher = new SkillHubThreadFactory("skillhub-test-publisher").newThread(() -> {
            try (var permit = coordinator.awaitPublication(Duration.ofSeconds(3)).orElseThrow()) {
                acquired.countDown();
                release.await(3, TimeUnit.SECONDS);
                completion.complete(null);
            } catch (InterruptedException | RuntimeException error) {
                completion.completeExceptionally(error);
            }
        });
        publisher.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (publisher.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThrows(TimeoutException.class, () -> coordinator.acquireUsage(Duration.ZERO));
        var inherited = initial.retain();
        initial.close();
        assertFalse(acquired.await(25, TimeUnit.MILLISECONDS));
        inherited.close();
        assertTrue(acquired.await(2, TimeUnit.SECONDS));
        release.countDown();
        publisher.join(3000);
        completion.get(3, TimeUnit.SECONDS);
    }

    @Test
    void timeoutRestoresAdmissionAndLocalRecoveryFailureBlocksCalls() throws Exception {
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        assertThrows(TimeoutException.class, () -> coordinator.acquireUsage(Duration.ZERO));
        coordinator.markReady();
        try (var initial = coordinator.acquireUsage()) {
            assertTrue(coordinator.awaitPublication(Duration.ofMillis(5)).isEmpty());
            try (var additional = coordinator.acquireUsage(Duration.ZERO)) {
                assertTrue(coordinator.isReady());
            }
        }
        coordinator.block(new IllegalStateException("injected recovery failure"));
        assertFalse(coordinator.isReady());
        assertThrows(IllegalStateException.class, () -> coordinator.acquireUsage(Duration.ZERO));
        assertThrows(IllegalStateException.class, coordinator::markReady);
    }

    @Test
    void shutdownRetainsBoundaryUntilInheritedWorkCompletes() throws Exception {
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        coordinator.markReady();
        var usage = coordinator.acquireUsage();
        var child = usage.retain();
        assertFalse(coordinator.awaitShutdown(Duration.ZERO));
        assertThrows(IllegalStateException.class, () -> coordinator.acquireUsage(Duration.ZERO));
        usage.close();
        assertFalse(coordinator.awaitShutdown(Duration.ZERO));
        child.close();
        assertTrue(coordinator.awaitShutdown(Duration.ofSeconds(1)));
    }
}

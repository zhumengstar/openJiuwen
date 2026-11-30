/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillPublicationCoordinator;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Directory usage, context inheritance across threads, concurrent calls and
 * release on failure paths.
 *
 * @since 2026-10-23
 */
class SkillInvocationGuardTest {
    @Test
    void toolCapturesActiveContextAcrossThreads() throws Exception {
        AtomicInteger released = new AtomicInteger();
        Object actual = new Object();
        var guard = new SkillInvocationGuard(timeout -> released::incrementAndGet, Duration.ofSeconds(1));
        var root = guard.begin(actual);
        var tool = CompletableFuture.supplyAsync(() -> root.context().retain(actual))
                .get(2, TimeUnit.SECONDS);
        root.close();
        assertThat(released).hasValue(0);
        tool.close();
        assertThat(released).hasValue(1);
    }

    @Test
    void nestedRetentionReleasesDirectoryOnceAcrossThreads() throws Exception {
        AtomicInteger released = new AtomicInteger();
        var guard = new SkillInvocationGuard(timeout -> released::incrementAndGet, Duration.ofSeconds(1));
        Object agent = new Object();
        var parent = guard.begin(agent);
        var child = parent.retain();
        CompletableFuture.runAsync(parent::close).get(2, TimeUnit.SECONDS);
        parent.close();
        assertThat(released).hasValue(0);
        CompletableFuture.runAsync(child::close).get(2, TimeUnit.SECONDS);
        child.close();
        assertThat(released).hasValue(1);
    }

    @Test
    void nestedAgentsShareAContextWithoutWaiting() {
        var guard = new SkillInvocationGuard();
        Object first = new Object();
        Object second = new Object();
        try (var a = guard.begin(first); var b = guard.begin(second)) {
            try (var nested = guard.begin(second, a.context()); var same = guard.begin(first, a.context())) {
                assertThat(nested.context()).isSameAs(a.context());
                assertThat(same.context()).isSameAs(a.context());
            }
        }
    }

    @Test
    void sameActualAgentRunsConcurrentlyAcrossGuardInstances() throws Exception {
        var guard = new SkillInvocationGuard();
        var another = new SkillInvocationGuard();
        Object agent = new Object();

        try (
                var first = guard.begin(agent); var second = another.begin(agent)) {
            assertThat(first.context()).isNotSameAs(second.context());
        }
    }

    @Test
    void publicationCannotMoveDirectoriesBeforeLastChildEnds() throws Exception {
        var coordinator = new SkillPublicationCoordinator();
        coordinator.markReady();
        var guard = new SkillInvocationGuard(timeout -> {
            try {
                return coordinator.acquireUsage(timeout);
            } catch (InterruptedException | TimeoutException failure) {
                throw new IllegalStateException(failure);
            }
        }, Duration.ofSeconds(1));
        var root = guard.begin(new Object());
        var child = root.retain();
        root.close();
        assertThat(coordinator.awaitPublication(Duration.ZERO)).isEmpty();
        child.close();
        try (var permit = coordinator.awaitPublication(Duration.ofSeconds(1)).orElseThrow()) {
            assertThat(permit).isNotNull();
        }
    }
}

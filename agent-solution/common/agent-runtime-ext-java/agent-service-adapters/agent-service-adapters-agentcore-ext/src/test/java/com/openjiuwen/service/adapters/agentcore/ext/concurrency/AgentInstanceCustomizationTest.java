/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.concurrency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Verifies task initialization before publication, concurrency and failure cleanup.
 *
 * @since 0.1.2
 */
class AgentInstanceCustomizationTest {
    @Test
    void initializesBeforePublicationWithoutBlockingOtherConversations() throws Exception {
        AgentFactory factory = mock(AgentFactory.class);
        Object first = new Object();
        Object second = new Object();
        when(factory.create()).thenReturn(first, second);
        AgentInstanceManager manager = new AgentInstanceManager(factory);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        AtomicInteger initialized = new AtomicInteger();
        manager.setAgentInitializer(agent -> {
            if (agent == first) {
                entered.countDown();
                try {
                    assertThat(proceed.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException failure) {
                    throw new IllegalStateException(failure);
                }
            }
            initialized.incrementAndGet();
        });
        ExecutorService executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1));
        try {
            var acquisition = executor.submit(() -> manager.acquire("Aa"));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(manager.get("Aa")).isNotSameAs(first);
            assertThat(acquisition.isDone()).isFalse();
            assertThatThrownBy(() -> manager.acquire("Aa")).isInstanceOf(ConversationBusyException.class);
            // Aa and BB hash to the same map bin; initialization must not hold its lock.
            assertThat(manager.acquire("BB")).isSameAs(second);
            assertThat(initialized.get()).isEqualTo(1);
            proceed.countDown();
            assertThat(acquisition.get(5, TimeUnit.SECONDS)).isSameAs(first);
            assertThat(manager.get("Aa")).isSameAs(first);
            assertThat(initialized.get()).isEqualTo(2);
            manager.release("Aa", first);
            manager.release("BB", second);
            verify(factory).destroy(first);
            verify(factory).destroy(second);
        } finally {
            proceed.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void failedInitializationCleansUpAndPreservesPrimaryFailure() {
        AgentFactory factory = mock(AgentFactory.class);
        Object failed = new Object();
        Object next = new Object();
        when(factory.create()).thenReturn(failed, next);
        var primary = new IllegalArgumentException("customization failed");
        var cleanup = new IllegalStateException("destroy failed");
        doThrow(cleanup).when(factory).destroy(failed);
        AgentInstanceManager manager = new AgentInstanceManager(factory);
        manager.setAgentInitializer(agent -> {
            if (agent == failed) {
                throw primary;
            }
        });
        assertThatThrownBy(() -> manager.acquire("task")).isSameAs(primary)
                .hasSuppressedException(cleanup);
        assertThat(manager.get("task")).isNull();
        manager.release("task", failed);
        verify(factory, times(1)).destroy(failed);
        assertThat(manager.acquire("task")).isSameAs(next);
        manager.release("task", next);
        manager.release("task", next);
        verify(factory, times(1)).destroy(next);
    }

    @Test
    void initializerIsBoundOnceAndCannotChangeAfterAcquisition() {
        AgentFactory factory = mock(AgentFactory.class);
        when(factory.create()).thenReturn(new Object());
        AgentInstanceManager configured = new AgentInstanceManager(factory);
        configured.setAgentInitializer(agent -> { });
        assertThatThrownBy(() -> configured.setAgentInitializer(agent -> { }))
                .isInstanceOf(IllegalStateException.class);
        AgentInstanceManager alreadyUsed = new AgentInstanceManager(factory);
        Object agent = alreadyUsed.acquire("task");
        alreadyUsed.release("task", agent);
        assertThatThrownBy(() -> alreadyUsed.setAgentInitializer(value -> { }))
                .isInstanceOf(IllegalStateException.class);
    }
}

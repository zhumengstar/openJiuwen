/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.caller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.bus.forwarding.spi.AgentBusRequestSubmitter;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.bus.consumer.caller.RuntimeRdcClient.ResolvedRoute;
import com.openjiuwen.service.bus.consumer.caller.RuntimeRdcClient.RouteCandidate;
import com.openjiuwen.service.bus.consumer.caller.RuntimeRdcClient.RouteDiscoveryException;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Verifies discovery-failure boundaries before Bus submission: a discovery or
 * resolution failure, an empty candidate list, and a late discovery after
 * cancellation or timeout must all complete without submitting to the broker.
 *
 * @since 2026-09-20
 */
class RuntimeRdcCallerBoundaryTest {
    private final RuntimeRdcClient client = mock(RuntimeRdcClient.class);

    @Test
    void preservesCandidateOrderAndResolvedFields() {
        when(client.findCandidates("tenant", "agent")).thenReturn(List.of(
                new RouteCandidate("b", "handle-b"), new RouteCandidate("a", "handle-a")));
        assertThat(client.findCandidates("tenant", "agent"))
                .extracting(RouteCandidate::serviceId).containsExactly("b", "a");
        when(client.resolve("tenant", "opaque")).thenReturn(
                new ResolvedRoute("https://agent/a2a", "instance", "key", "protocol"));
        assertThat(client.resolve("tenant", "opaque"))
                .isEqualTo(new ResolvedRoute("https://agent/a2a", "instance", "key", "protocol"));
    }

    @Test
    void completesDiscoveryFailuresWithoutSubmittingOrLeaking() {
        List<Object> submitted = new ArrayList<>();
        AgentBusRemoteAgentCaller caller = caller(submitted::add);
        org.mockito.Mockito.doThrow(new RouteDiscoveryException("Agent discovery failed: HTTP 503"))
                .when(client).findCandidates(anyString(), anyString());
        var result = caller.callOutcome(call(false), mock(RemoteAgentCaller.EventObserver.class));
        assertThat(result).isCompletedExceptionally();
        assertThatThrownBy(result::join).hasCauseInstanceOf(RouteDiscoveryException.class);
        assertThat(caller.pendingCount()).isZero();
        assertThat(submitted).isEmpty();
    }

    @Test
    void completesEmptyCandidatesAndResolveFailureBeforeSubmission() {
        AgentBusRequestSubmitter submitter = mock(AgentBusRequestSubmitter.class);
        AgentBusRemoteAgentCaller caller = new AgentBusRemoteAgentCaller(client, submitter, Runnable::run,
                "tenant", "source", 5000L);
        when(client.findCandidates(anyString(), anyString())).thenReturn(List.of());
        assertThatThrownBy(() -> caller.callOutcome(call(false), mock(RemoteAgentCaller.EventObserver.class)).join())
                .hasCauseInstanceOf(IllegalStateException.class);
        when(client.findCandidates(anyString(), anyString()))
                .thenReturn(List.of(new RouteCandidate("target", "handle-target")));
        when(client.resolve(anyString(), anyString()))
                .thenThrow(new RouteDiscoveryException("Agent route resolution failed: HTTP 404"));
        assertThatThrownBy(() -> caller.callOutcome(call(true), mock(RemoteAgentCaller.EventObserver.class)).join())
                .hasCauseInstanceOf(RouteDiscoveryException.class);
        org.mockito.Mockito.verifyNoInteractions(submitter);
        assertThat(caller.pendingCount()).isZero();
    }

    @Test
    void lateDiscoveryAfterCancellationDoesNotSubmit() throws Exception {
        assertLateDiscovery(false);
    }

    @Test
    void lateDiscoveryAfterTimeoutDoesNotSubmit() throws Exception {
        assertLateDiscovery(true);
    }

    private void assertLateDiscovery(boolean timeout) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch drained = new CountDownLatch(1);
        AgentBusRequestSubmitter submitter = mock(AgentBusRequestSubmitter.class);
        when(client.findCandidates(anyString(), anyString())).thenAnswer(invocation -> {
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return List.of(new RouteCandidate("target", "handle-target"));
        });
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(4));
        try {
            AgentBusRemoteAgentCaller caller = new AgentBusRemoteAgentCaller(client, submitter, executor,
                    "tenant", "source", timeout ? 100L : 5000L);
            CompletableFuture<?> result = caller.callOutcome(call(false), mock(RemoteAgentCaller.EventObserver.class));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            if (timeout) {
                assertThatThrownBy(() -> result.get(3, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(java.util.concurrent.TimeoutException.class);
            } else {
                assertThat(result.cancel(false)).isTrue();
            }
            release.countDown();
            executor.execute(drained::countDown);
            assertThat(drained.await(5, TimeUnit.SECONDS)).isTrue();
            org.mockito.Mockito.verifyNoInteractions(submitter);
            assertThat(caller.pendingCount()).isZero();
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    private AgentBusRemoteAgentCaller caller(java.util.function.Consumer<Object> submissions) {
        AgentBusRequestSubmitter submitter = mock(AgentBusRequestSubmitter.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            submissions.accept(invocation.getArgument(0));
            throw new AssertionError("Discovery failure must not submit");
        }).when(submitter).submit(any());
        return new AgentBusRemoteAgentCaller(client, submitter, Runnable::run, "tenant", "source", 5000L);
    }

    private static RemoteCall call(boolean streaming) {
        return new RemoteCall("agent", "hello", "context", null,
                Map.of(), Map.of(), streaming);
    }
}

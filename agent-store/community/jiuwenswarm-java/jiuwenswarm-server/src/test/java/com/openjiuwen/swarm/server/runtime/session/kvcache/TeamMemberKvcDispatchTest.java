package com.openjiuwen.swarm.server.runtime.session.kvcache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.kvcache.KVCacheIdentity;
import com.openjiuwen.core.kvcache.KVCacheRuntime;
import com.openjiuwen.swarm.agents.harness.team.TeamKvCacheGate;
import com.openjiuwen.swarm.agents.harness.team.TeamKvCacheHooks;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

class TeamMemberKvcDispatchTest {

    private KVCacheRuntime runtime;
    private CapturingSpanProcessor spanProcessor;
    private SdkTracerProvider tracerProvider;

    @BeforeEach
    void setUp() {
        runtime = mock(KVCacheRuntime.class);
        when(runtime.prepare(org.mockito.ArgumentMatchers.any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(runtime.suspend(org.mockito.ArgumentMatchers.any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(runtime.release(org.mockito.ArgumentMatchers.any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        TeamKvCacheGate.setEnabledSupplier(() -> true);
        TeamMemberKvcDispatch.setRuntimeSupplier(() -> runtime);
        spanProcessor = new CapturingSpanProcessor();
        tracerProvider = SdkTracerProvider.builder().addSpanProcessor(spanProcessor).build();
        Tracer tracer = tracerProvider.get("kvc-dispatch-test");
        KvCacheTrajectorySpans.setTracerSupplier(() -> tracer);
    }

    @AfterEach
    void tearDown() {
        KvCacheTrajectorySpans.setTracerSupplier(null);
        tracerProvider.shutdown();
        TeamKvCacheGate.setEnabledSupplier(() -> false);
        TeamMemberKvcDispatch.setRuntimeSupplier(null);
        TeamKvCacheHooks.setMemberDispatcher(null);
    }

    @Test
    void prefetchCallsPrepareWithMemberIdentity() {
        KVCacheIdentity expected = new KVCacheIdentity(
                "team:sess-1:team:TeamA:member:worker", "sess-1");

        CompletableFuture<Boolean> result = TeamMemberKvcDispatch.dispatch(
                TeamKvCacheHooks.MemberKvcSignal.PREFETCH, "sess-1", "TeamA", "worker");

        assertThat(result).isCompletedWithValue(true);
        verify(runtime).prepare(expected);
    }

    @Test
    void offloadCallsSuspendWithMemberIdentity() {
        KVCacheIdentity expected = new KVCacheIdentity(
                "team:sess-1:team:TeamA:member:worker", "sess-1");

        TeamMemberKvcDispatch.dispatch(
                TeamKvCacheHooks.MemberKvcSignal.OFFLOAD, "sess-1", "TeamA", "worker");

        verify(runtime).suspend(expected);
    }

    @Test
    void evictCallsReleaseWithMemberIdentity() {
        KVCacheIdentity expected = new KVCacheIdentity(
                "team:sess-1:team:TeamA:member:worker", "sess-1");

        TeamMemberKvcDispatch.dispatch(
                TeamKvCacheHooks.MemberKvcSignal.EVICT, "sess-1", "TeamA", "worker");

        verify(runtime).release(expected);
    }

    @Test
    void gateOffSkipsRuntimeWithoutRemoteCall() {
        TeamKvCacheGate.setEnabledSupplier(() -> false);

        CompletableFuture<Boolean> result = TeamMemberKvcDispatch.dispatch(
                TeamKvCacheHooks.MemberKvcSignal.PREFETCH, "sess-1", "TeamA", "worker");

        assertThat(result).isCompletedWithValue(false);
        verify(runtime, never()).prepare(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void blankMemberIdSkipsRuntime() {
        CompletableFuture<Boolean> result = TeamMemberKvcDispatch.dispatch(
                TeamKvCacheHooks.MemberKvcSignal.PREFETCH, "sess-1", "TeamA", "  ");

        assertThat(result).isCompletedWithValue(false);
        verify(runtime, never()).prepare(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void unavailableRuntimeSkipsWithoutRemoteCall() {
        TeamMemberKvcDispatch.setRuntimeSupplier(() -> null);

        CompletableFuture<Boolean> result = TeamMemberKvcDispatch.dispatch(
                TeamKvCacheHooks.MemberKvcSignal.PREFETCH, "sess-1", "TeamA", "worker");

        assertThat(result).isCompletedWithValue(false);
        verify(runtime, never()).prepare(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void dispatchEmitsKvcActionSpanForMember() {
        CompletableFuture<Boolean> result = TeamMemberKvcDispatch.dispatch(
                TeamKvCacheHooks.MemberKvcSignal.PREFETCH, "sess-1", "TeamA", "worker");

        assertThat(result).isCompletedWithValue(true);
        assertThat(spanProcessor.ended()).hasSize(1);
        SpanData span = spanProcessor.ended().get(0);
        assertThat(span.getName()).isEqualTo("kvc prefetch");
        assertThat(attr(span, KvCacheTrajectorySpans.ATTR_RECORD_KIND))
                .isEqualTo(KvCacheTrajectorySpans.RECORD_KIND_KVC);
        assertThat(attr(span, KvCacheTrajectorySpans.ATTR_KVC_ACTION)).isEqualTo("prefetch");
        assertThat(attr(span, KvCacheTrajectorySpans.ATTR_KVC_CACHE_ID))
                .isEqualTo("team:sess-1:team:TeamA:member:worker");
        assertThat(attr(span, KvCacheTrajectorySpans.ATTR_KVC_TRIGGER)).isEqualTo("member_lifecycle");
        assertThat(attr(span, KvCacheTrajectorySpans.ATTR_KVC_RESULT)).isEqualTo("ok");
        assertThat(attr(span, KvCacheTrajectorySpans.ATTR_SUBJECT_ID)).isEqualTo("worker");
        assertThat(attr(span, KvCacheTrajectorySpans.ATTR_SUBJECT_KIND)).isEqualTo("team_member");
        assertThat(attr(span, KvCacheTrajectorySpans.ATTR_SUBJECT_SESSION_ID)).isEqualTo("sess-1");
        assertThat(attr(span, KvCacheTrajectorySpans.ATTR_CONVERSATION_ID)).isEqualTo("sess-1");
        assertThat(attr(span, KvCacheTrajectorySpans.ATTR_AGENT_MODE)).isEqualTo("team");
    }

    @Test
    void failedDispatchEmitsFailedActionSpan() {
        when(runtime.release(org.mockito.ArgumentMatchers.any()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("evict boom")));

        CompletableFuture<Boolean> result = TeamMemberKvcDispatch.dispatch(
                TeamKvCacheHooks.MemberKvcSignal.EVICT, "sess-1", "TeamA", "worker");

        assertThat(result).isCompletedExceptionally();
        assertThat(spanProcessor.ended()).hasSize(1);
        SpanData span = spanProcessor.ended().get(0);
        assertThat(span.getName()).isEqualTo("kvc evict");
        assertThat(attr(span, KvCacheTrajectorySpans.ATTR_KVC_RESULT)).isEqualTo("failed");
        assertThat(attr(span, KvCacheTrajectorySpans.ATTR_KVC_DETAIL)).isEqualTo("evict boom");
        assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    }

    private static String attr(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }
}

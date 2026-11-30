package com.openjiuwen.swarm.server.runtime.session.kvcache;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class KvCacheTrajectorySpansTest {

    private CapturingSpanProcessor processor;
    private SdkTracerProvider provider;

    @BeforeEach
    void setUp() {
        processor = new CapturingSpanProcessor();
        provider = SdkTracerProvider.builder().addSpanProcessor(processor).build();
        Tracer tracer = provider.get("kvc-span-test");
        KvCacheTrajectorySpans.setTracerSupplier(() -> tracer);
    }

    @AfterEach
    void tearDown() {
        KvCacheTrajectorySpans.setTracerSupplier(null);
        provider.shutdown();
    }

    @Test
    void recordsActionSpanWithRoutingAttributes() {
        KvCacheTrajectorySpans.KvcActionSpan span = KvCacheTrajectorySpans.start(facts("prefetch"));
        span.finish(Boolean.TRUE, null);

        SpanData ended = processor.ended().get(0);
        assertThat(ended.getName()).isEqualTo("kvc prefetch");
        assertThat(ended.getKind()).isEqualTo(SpanKind.INTERNAL);
        assertThat(attr(ended, KvCacheTrajectorySpans.ATTR_RECORD_KIND))
                .isEqualTo(KvCacheTrajectorySpans.RECORD_KIND_KVC);
        assertThat(attr(ended, KvCacheTrajectorySpans.ATTR_SCHEMA_VERSION)).isEqualTo("2");
        assertThat(attr(ended, KvCacheTrajectorySpans.ATTR_CONVERSATION_ID)).isEqualTo("sess-1");
        assertThat(attr(ended, KvCacheTrajectorySpans.ATTR_AGENT_MODE)).isEqualTo("work");
        assertThat(attr(ended, KvCacheTrajectorySpans.ATTR_SUBJECT_ID)).isEqualTo("main");
        assertThat(attr(ended, KvCacheTrajectorySpans.ATTR_SUBJECT_KIND)).isEqualTo("main_agent");
        assertThat(attr(ended, KvCacheTrajectorySpans.ATTR_SUBJECT_SESSION_ID)).isEqualTo("sess-1");
        assertThat(attr(ended, KvCacheTrajectorySpans.ATTR_KVC_ACTION)).isEqualTo("prefetch");
        assertThat(attr(ended, KvCacheTrajectorySpans.ATTR_KVC_CACHE_ID)).isEqualTo("sess-1");
        assertThat(attr(ended, KvCacheTrajectorySpans.ATTR_KVC_TRIGGER)).isEqualTo("session_prepare");
        assertThat(attr(ended, KvCacheTrajectorySpans.ATTR_KVC_RESULT)).isEqualTo("ok");
    }

    @Test
    void marksSkippedWhenProviderReportsFalse() {
        KvCacheTrajectorySpans.KvcActionSpan span = KvCacheTrajectorySpans.start(facts("offload"));
        span.finish(Boolean.FALSE, null);

        SpanData ended = processor.ended().get(0);
        assertThat(ended.getName()).isEqualTo("kvc offload");
        assertThat(attr(ended, KvCacheTrajectorySpans.ATTR_KVC_RESULT)).isEqualTo("skipped");
    }

    @Test
    void marksFailedWithBoundedDetailAndErrorStatus() {
        String longMessage = "provider endpoint failed: " + "x".repeat(500);
        KvCacheTrajectorySpans.KvcActionSpan span = KvCacheTrajectorySpans.start(facts("evict"));
        span.finish(null, new IllegalStateException(longMessage));

        SpanData ended = processor.ended().get(0);
        assertThat(attr(ended, KvCacheTrajectorySpans.ATTR_KVC_RESULT)).isEqualTo("failed");
        assertThat(ended.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        String detail = attr(ended, KvCacheTrajectorySpans.ATTR_KVC_DETAIL);
        assertThat(detail).hasSize(200);
        assertThat(detail).startsWith("provider endpoint failed: ");
        assertThat(ended.getStatus().getDescription()).hasSize(200);
    }

    @Test
    void usesExceptionNameWhenMessageIsBlank() {
        KvCacheTrajectorySpans.KvcActionSpan span = KvCacheTrajectorySpans.start(facts("evict"));
        span.finish(null, new IllegalStateException(" "));

        SpanData ended = processor.ended().get(0);
        assertThat(attr(ended, KvCacheTrajectorySpans.ATTR_KVC_DETAIL)).isEqualTo("IllegalStateException");
    }

    @Test
    void noOpWhenTracerUnavailable() {
        KvCacheTrajectorySpans.setTracerSupplier(() -> null);

        KvCacheTrajectorySpans.KvcActionSpan span = KvCacheTrajectorySpans.start(facts("prefetch"));
        assertThatCode(() -> span.finish(Boolean.TRUE, null)).doesNotThrowAnyException();
        assertThat(processor.ended()).isEmpty();
    }

    @Test
    void noOpWhenSupplierFails() {
        KvCacheTrajectorySpans.setTracerSupplier(() -> {
            throw new IllegalStateException("observability closed");
        });

        KvCacheTrajectorySpans.KvcActionSpan span = KvCacheTrajectorySpans.start(facts("prefetch"));
        assertThatCode(() -> span.finish(Boolean.TRUE, null)).doesNotThrowAnyException();
        assertThat(processor.ended()).isEmpty();
    }

    private static KvCacheTrajectorySpans.KvcActionFacts facts(String action) {
        return new KvCacheTrajectorySpans.KvcActionFacts(action, "sess-1", "sess-1",
                "session_prepare", "main", "Assistant", "main_agent", "work");
    }

    private static String attr(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }
}

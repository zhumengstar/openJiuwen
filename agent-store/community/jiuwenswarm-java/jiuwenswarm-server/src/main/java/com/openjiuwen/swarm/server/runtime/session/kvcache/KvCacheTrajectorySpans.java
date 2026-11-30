/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session.kvcache;

import com.openjiuwen.extensions.trajectory.TrajectoryObservability;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Emits one trajectory span per dispatched KV-cache affinity action.
 *
 * <p>The affinity actions (prefetch / offload / evict) dispatched by the
 * product session lifecycle and the Team member dispatcher previously left
 * only log lines; this class turns each dispatched action into a
 * {@code record.kind=kvc} OTel span through the active Agent Core trajectory
 * tracer, so the actions become visible in the WebUI trajectory while the
 * store, push, and read pipeline stay untouched (records carry the full OTLP
 * JSON inline).</p>
 *
 * <p>Lifecycle actions run outside any request, so their spans carry no turn
 * attributes: the WebUI renders them as standalone groups between turns.
 * Every failure inside the emission path is fail-open: trajectory recording
 * must never break a cache action.</p>
 *
 * @since 0.2.5
 */
public final class KvCacheTrajectorySpans {

    private static final Logger LOG = LoggerFactory.getLogger(KvCacheTrajectorySpans.class);

    /** Trajectory record kind stamped on every KVC action span. */
    public static final String RECORD_KIND_KVC = "kvc";

    /** KVC action wire value: prefetch. */
    public static final String ACTION_PREFETCH = "prefetch";

    /** KVC action wire value: offload. */
    public static final String ACTION_OFFLOAD = "offload";

    /** KVC action wire value: evict. */
    public static final String ACTION_EVICT = "evict";

    /** Semantic-convention key of the dispatched action. */
    public static final String ATTR_KVC_ACTION = "openjiuwen.kvc.action";

    /** Semantic-convention key of the targeted cache id. */
    public static final String ATTR_KVC_CACHE_ID = "openjiuwen.kvc.cache_id";

    /** Semantic-convention key of the lifecycle trigger. */
    public static final String ATTR_KVC_TRIGGER = "openjiuwen.kvc.trigger";

    /** Semantic-convention key of the action outcome. */
    public static final String ATTR_KVC_RESULT = "openjiuwen.kvc.result";

    /** Semantic-convention key of a bounded failure detail. */
    public static final String ATTR_KVC_DETAIL = "openjiuwen.kvc.detail";

    /** Semantic-convention key of the trajectory record kind. */
    public static final String ATTR_RECORD_KIND = "openjiuwen.trajectory.record.kind";

    /** Semantic-convention key of the trajectory schema version. */
    public static final String ATTR_SCHEMA_VERSION = "openjiuwen.trajectory.schema_version";

    /** GenAI conversation id binding the span to the session. */
    public static final String ATTR_CONVERSATION_ID = "gen_ai.conversation.id";

    /** Semantic-convention key of the swarm agent mode. */
    public static final String ATTR_AGENT_MODE = "openjiuwen.agent.mode";

    /** Semantic-convention key of the execution subject id. */
    public static final String ATTR_SUBJECT_ID = "openjiuwen.execution.subject.id";

    /** Semantic-convention key of the execution subject display name. */
    public static final String ATTR_SUBJECT_DISPLAY_NAME =
            "openjiuwen.execution.subject.display_name";

    /** Semantic-convention key of the execution subject kind. */
    public static final String ATTR_SUBJECT_KIND = "openjiuwen.execution.subject.kind";

    /** Semantic-convention key of the execution subject session id. */
    public static final String ATTR_SUBJECT_SESSION_ID =
            "openjiuwen.execution.subject.session_id";
    private static final String SCHEMA_VERSION = "2";
    private static final String RESULT_OK = "ok";
    private static final String RESULT_SKIPPED = "skipped";
    private static final String RESULT_FAILED = "failed";
    private static final int MAX_DETAIL_LENGTH = 200;

    private static volatile Supplier<Tracer> tracerSupplier = KvCacheTrajectorySpans::activeTracer;

    private KvCacheTrajectorySpans() {
    }

    /**
     * Replace the tracer supplier (tests inject here).
     *
     * @param supplier tracer supplier, {@code null} restores the default
     * @since 0.2.5
     */
    public static void setTracerSupplier(Supplier<Tracer> supplier) {
        tracerSupplier = supplier == null ? KvCacheTrajectorySpans::activeTracer : supplier;
    }

    /**
     * Open one KVC action span, or a no-op handle when trajectory
     * observability is unavailable.
     *
     * @param facts identity and routing facts of the action
     * @return the open span handle, never {@code null}
     * @since 0.2.5
     */
    public static KvcActionSpan start(KvcActionFacts facts) {
        Objects.requireNonNull(facts, "facts");
        try {
            Tracer tracer = tracerSupplier.get();
            if (tracer == null) {
                return KvcActionSpan.NOOP;
            }
            Span span = tracer.spanBuilder(spanName(facts.action()))
                    .setSpanKind(SpanKind.INTERNAL)
                    .startSpan();
            stampAttributes(span, facts);
            return new KvcActionSpan(span);
        } catch (NullPointerException | IllegalStateException | SecurityException ex) {
            LOG.warn("KVC trajectory span start failed: {}", ex.getMessage());
            return KvcActionSpan.NOOP;
        }
    }

    /**
     * Identity and routing facts of one dispatched KVC action.
     *
     * @param action             wire action value: {@code prefetch|offload|evict}
     * @param sessionId          product session id owning the cache
     * @param cacheId            targeted cache identity
     * @param trigger            lifecycle trigger that dispatched the action
     * @param subjectId          execution subject id shown by the WebUI
     * @param subjectDisplayName execution subject display name
     * @param subjectKind        execution subject kind
     * @param agentMode          swarm agent mode: {@code work|code|team}
     * @since 0.2.5
     */
    public record KvcActionFacts(String action, String sessionId, String cacheId, String trigger,
                                 String subjectId, String subjectDisplayName, String subjectKind,
                                 String agentMode) {
    }

    /**
     * Handle of one open KVC action span; finishing is idempotent.
     *
     * @since 0.2.5
     */
    public static final class KvcActionSpan {

        /** No-op handle used when trajectory observability is unavailable. */
        public static final KvcActionSpan NOOP = new KvcActionSpan(null);

        private final Span span;

        private KvcActionSpan(Span span) {
            this.span = span;
        }

        /**
         * Close the span with the action outcome.
         *
         * @param succeeded provider-reported outcome, {@code null} when the
         *                  action failed exceptionally
         * @param error     action failure, or {@code null} on completion
         */
        public void finish(Boolean succeeded, Throwable error) {
            Span open = span;
            if (open == null) {
                return;
            }
            try {
                if (error != null) {
                    String detail = boundedDetail(error);
                    open.setAttribute(ATTR_KVC_RESULT, RESULT_FAILED);
                    open.setAttribute(ATTR_KVC_DETAIL, detail);
                    open.setStatus(StatusCode.ERROR, detail);
                    open.end();
                    return;
                }
                open.setAttribute(ATTR_KVC_RESULT,
                        Boolean.TRUE.equals(succeeded) ? RESULT_OK : RESULT_SKIPPED);
                open.end();
            } catch (NullPointerException | IllegalStateException | SecurityException ex) {
                LOG.warn("KVC trajectory span finish failed: {}", ex.getMessage());
            }
        }
    }

    private static Tracer activeTracer() {
        if (!TrajectoryObservability.isAvailable()) {
            return null;
        }
        return TrajectoryObservability.active().getTracer();
    }

    private static String spanName(String action) {
        return "kvc " + action;
    }

    private static void stampAttributes(Span span, KvcActionFacts facts) {
        span.setAttribute(ATTR_RECORD_KIND, RECORD_KIND_KVC);
        span.setAttribute(ATTR_SCHEMA_VERSION, SCHEMA_VERSION);
        span.setAttribute(ATTR_CONVERSATION_ID, facts.sessionId());
        span.setAttribute(ATTR_AGENT_MODE, facts.agentMode());
        span.setAttribute(ATTR_SUBJECT_ID, facts.subjectId());
        span.setAttribute(ATTR_SUBJECT_DISPLAY_NAME, facts.subjectDisplayName());
        span.setAttribute(ATTR_SUBJECT_KIND, facts.subjectKind());
        span.setAttribute(ATTR_SUBJECT_SESSION_ID, facts.sessionId());
        span.setAttribute(ATTR_KVC_ACTION, facts.action());
        span.setAttribute(ATTR_KVC_CACHE_ID, facts.cacheId());
        span.setAttribute(ATTR_KVC_TRIGGER, facts.trigger());
    }

    private static String boundedDetail(Throwable error) {
        String message = error.getMessage();
        String detail = message == null || message.isBlank() ? error.getClass().getSimpleName()
                : message;
        return detail.length() <= MAX_DETAIL_LENGTH ? detail
                : detail.substring(0, MAX_DETAIL_LENGTH);
    }
}

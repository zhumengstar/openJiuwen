/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.versatile.agentfw;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Result normalization shared by the Versatile handlers: folds query-mode chunks into an
 * assistant result, enriches delegate interrupts and drives the stream terminal.
 * Internal to the Versatile adapter family (used by {@link VersatileAgentHandler} and the
 * controller-handoff adapter); not a stable API for business code.
 *
 * <p>Callers pass their own {@link Logger} and a log label so that logger names and log
 * texts stay those of the calling handler.
 *
 * @since 2026-10-26
 */
public final class VersatileQueryResults {
    private static final String INTERRUPT_MESSAGE = "Remote agent requires input";

    private VersatileQueryResults() {
    }

    /**
     * Folds the chunks of a non-stream invocation into the assistant result map.
     *
     * @param request the current serve request
     * @param chunks all chunks produced by the response extractor, including the final events
     * @param log the caller's logger
     * @param label log prefix of the caller, e.g. {@code "Versatile query"}
     * @return the assistant result ({@code role} / {@code content}, optionally {@code _interrupt}
     *         or {@code intent_id})
     * @throws IllegalStateException when a {@code TYPE_ERROR} chunk is present
     */
    public static Map<String, Object> resolve(ServeRequest request, List<QueryChunk> chunks,
            Logger log, String label) {
        ChunkAccumulator acc = new ChunkAccumulator(log, label);
        for (QueryChunk chunk : chunks) {
            acc.process(chunk, request);
        }
        return acc.buildResult(request);
    }

    private static final class ChunkAccumulator {
        private final Logger log;
        private final String label;
        private boolean isInterrupted;
        private Map<String, Object> interruptPayload;
        private final List<String> interruptMessages = new ArrayList<>();
        private Map<String, Object> a2aDelegatePayload;
        private Object legacyAnswerContent;
        private String ambiguousIntentId;

        ChunkAccumulator(Logger log, String label) {
            this.log = log;
            this.label = label;
        }

        void process(QueryChunk chunk, ServeRequest request) {
            if (QueryChunk.TYPE_ERROR.equals(chunk.getType())) {
                log.error("{} returned remote error conversation_id={} error={}",
                        label, request.getConversationId(), chunk.getData());
                throw new IllegalStateException(String.valueOf(chunk.getData()));
            }
            if (QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())) {
                if (chunk.getData() instanceof Map<?, ?> m && isA2aDelegate(m)) {
                    a2aDelegatePayload = copyToStringMap(m);
                    return;
                }
                isInterrupted = true;
                interruptPayload = chunk.getData() instanceof Map<?, ?> m
                        ? copyToStringMap(m) : null;
                return;
            }
            Optional<Map<String, Object>> envelope = answerEnvelope(chunk.getData());
            if (envelope.isPresent()) {
                Object content = envelope.get().get("response_content");
                if (content == null) {
                    content = envelope.get().get("output");
                }
                legacyAnswerContent = content;
                if (envelope.get().get("intent_id") instanceof String intentId && !intentId.isBlank()) {
                    ambiguousIntentId = intentId;
                }
                return;
            }
            interruptMessages.add(String.valueOf(chunk.getData()));
        }

        Map<String, Object> buildResult(ServeRequest request) {
            if (a2aDelegatePayload != null) {
                return a2aDelegateResult(request, a2aDelegatePayload);
            }
            if (legacyAnswerContent != null) {
                Map<String, Object> result = assistantResult(legacyAnswerContent);
                if (ambiguousIntentId != null) {
                    result.put("intent_id", ambiguousIntentId);
                }
                return result;
            }
            if (isInterrupted) {
                Map<String, Object> result = assistantResult(
                        interruptPayload != null && interruptPayload.get("message") != null
                                ? String.valueOf(interruptPayload.get("message"))
                                : interruptMessage(interruptMessages));
                if (interruptPayload != null) {
                    result.put("_interrupt", interruptPayload);
                }
                log.info("{} returned interrupt conversation_id={}", label, request.getConversationId());
                return result;
            }
            return assistantResult(interruptMessage(interruptMessages));
        }
    }

    /**
     * Builds an assistant result map.
     *
     * @param content the assistant content, rendered with {@link String#valueOf(Object)}
     * @return a mutable map with {@code role=assistant} and {@code content}
     */
    public static Map<String, Object> assistantResult(Object content) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("role", "assistant");
        result.put("content", String.valueOf(content));
        return result;
    }

    /**
     * Enriches {@code a2a_delegate} interrupt chunks produced by the extractor
     * with {@code message} (from the current request's last user query) and
     * {@code _stream_mode}. The extractor cannot supply these because it only
     * sees SSE lines; the handler has the {@link ServeRequest}. Without this
     * enrichment, the orchestrator's streaming recursive-forward path would
     * lack the user query to forward to the next layer.
     *
     * @param chunks the chunks emitted by the response extractor before completion
     * @param request the current serve request, source of the user query and stream mode
     * @return the enriched chunk list (same size as the input when non-empty)
     */
    public static List<QueryChunk> enrichDelegateInterrupts(List<QueryChunk> chunks, ServeRequest request) {
        if (chunks == null || chunks.isEmpty()) {
            return chunks;
        }
        List<QueryChunk> result = new ArrayList<>(chunks.size());
        for (QueryChunk chunk : chunks) {
            if (QueryChunk.TYPE_INTERRUPT.equals(chunk.getType()) && chunk.getData() instanceof Map<?, ?> m
                    && isA2aDelegate(m)) {
                Map<String, Object> enriched = copyToStringMap(m);
                enriched.put("message", request.lastUserQuery());
                enriched.put("_stream_mode", request.isStream() ? "sse" : "");
                result.add(new QueryChunk(QueryChunk.TYPE_INTERRUPT, enriched));
            } else {
                result.add(chunk);
            }
        }
        return result;
    }

    /**
     * Forwards chunks to the observer, stopping early once it is cancelled.
     *
     * @param chunks the chunks to emit (may be {@code null})
     * @param observer the stream observer ({@code null} for non-stream invocations)
     */
    public static void emit(List<QueryChunk> chunks, QueryStreamObserver observer) {
        if (observer == null || chunks == null || chunks.isEmpty()) {
            return;
        }
        for (QueryChunk chunk : chunks) {
            if (observer.isCancelled()) {
                return;
            }
            observer.onNext(chunk);
        }
    }

    /**
     * Drives the stream terminal from the final events. finish() may have signalled a
     * terminal error as a TYPE_ERROR chunk (result-contract violation, unmapped agent_id,
     * stream closed without terminal, etc.). Calling onComplete() then would overwrite that
     * error terminal with a success terminal — see issue #51. Route it to onError instead,
     * mirroring the non-stream path which throws on TYPE_ERROR.
     *
     * @param request the current serve request
     * @param observer the stream observer
     * @param finalEvents the final events already emitted to the observer
     * @param log the caller's logger
     * @param label log prefix of the caller, e.g. {@code "Versatile streamQuery"}
     */
    public static void completeStream(ServeRequest request, QueryStreamObserver observer,
            List<QueryChunk> finalEvents, Logger log, String label) {
        Optional<QueryChunk> terminalError = finalEvents.stream()
                .filter(c -> QueryChunk.TYPE_ERROR.equals(c.getType()))
                .findFirst();
        if (terminalError.isPresent()) {
            log.error("{} ended with error terminal conversation_id={} error={}",
                    label, request.getConversationId(), terminalError.get().getData());
            observer.onError(new IllegalStateException(String.valueOf(terminalError.get().getData())));
            return;
        }
        observer.onComplete();
        log.info("Completed {} conversation_id={}", label, request.getConversationId());
    }

    private static boolean isA2aDelegate(Map<?, ?> data) {
        Object context = data.get("context");
        if (!(context instanceof Map<?, ?> ctx)) {
            return false;
        }
        return "a2a_delegate".equals(ctx.get("_interrupt_kind"));
    }

    private static Map<String, Object> a2aDelegateResult(ServeRequest request, Map<String, Object> payload) {
        Object rc = payload.get("responseContent");
        String responseContent = rc instanceof String s ? s : "";
        Map<String, Object> result = assistantResult(responseContent);
        Map<String, Object> interrupt = new LinkedHashMap<>(payload);
        interrupt.put("message", request.lastUserQuery());
        interrupt.put("_stream_mode", request.isStream() ? "sse" : "");
        result.put("_interrupt", interrupt);
        return result;
    }

    private static Optional<Map<String, Object>> answerEnvelope(Object data) {
        if (!(data instanceof Map<?, ?> envelope) || !"answer".equals(envelope.get("type"))) {
            return Optional.empty();
        }
        if (envelope.get("response_content") == null && envelope.get("output") == null) {
            return Optional.empty();
        }
        Map<String, Object> typed = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : envelope.entrySet()) {
            typed.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return Optional.of(typed);
    }

    private static Map<String, Object> copyToStringMap(Map<?, ?> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (entry.getKey() != null) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }

    private static String interruptMessage(List<String> messages) {
        String joined = String.join("\n", messages.stream()
                .filter(message -> message != null && !message.isBlank())
                .distinct()
                .toList());
        return joined.isBlank() ? INTERRUPT_MESSAGE : joined;
    }
}

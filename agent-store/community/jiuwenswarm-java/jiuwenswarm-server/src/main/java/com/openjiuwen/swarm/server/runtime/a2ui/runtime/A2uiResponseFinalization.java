/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui.runtime;

import com.openjiuwen.swarm.server.runtime.a2ui.A2uiParser;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiProtocolSpec;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTypes.A2uiValidationResult;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.MiniJsonReader;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runtime helpers for validating and repairing assistant A2UI
 * responses.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/a2ui/runtime/response_finalization.py}.
 * Implements the public
 * {@link #finalizeA2uiAssistantContent(String, Object, String, A2uiRuntimeFinalizer.RepairCall, boolean, RetryWithoutA2UICall)}
 * orchestrator that:
 * <ol>
 *   <li>Skips when A2UI is disabled or the content has no A2UI
 *       marker.</li>
 *   <li>Runs a fast-path JSON-shape check on tagged blocks
 *       (with a 5-second wall-clock cap).</li>
 *   <li>If the fast path passes, returns the content unchanged.</li>
 *   <li>Otherwise invokes {@link A2uiRuntimeFinalizer} with a
 *       45-second wall-clock cap. On timeout the function emits a
 *       text-channel fallback; on repair failure it tries a
 *       no-A2UI retry of the user's query (if a callback is
 *       supplied) and otherwise returns a safe plain-text
 *       fallback.</li>
 * </ol>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Timeouts use {@link CompletableFuture#orTimeout} so
 *       callers never block past the configured budget.</li>
 *   <li>The retry-without-A2UI callback may return a synchronous
 *       value or a {@link CompletableFuture} (mirrors Python's
 *       awaitable callback).</li>
 *   <li>Public surface: one static method + the
 *       {@link RetryWithoutA2UICall} functional interface.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class A2uiResponseFinalization {

    private static final Logger LOG = LoggerFactory.getLogger(A2uiResponseFinalization.class);

    /** Wall-clock cap for the full repair chain. */
    public static final double FINALIZATION_TIMEOUT_SECONDS = 45.0;

    /** Wall-clock cap for the fast-path schema check. */
    public static final double FAST_PATH_TIMEOUT_SECONDS = 5.0;

    private A2uiResponseFinalization() {
    }

    /**
     * Functional shape of the optional retry-without-A2UI call.
     * Returns a value or a {@link CompletableFuture}; the response
     * is coerced to a String via the same rules as
     * {@link A2uiRuntimeFinalizer#coerceContent(Object)}.
     */
    @FunctionalInterface
    public interface RetryWithoutA2UICall {
        Object call(String userQuery);
    }

    /**
     * Validate and repair a complete assistant response when A2UI
     * is enabled. Mirrors Python's
     * {@code finalize_a2ui_assistant_content}.
     *
     * @param content                 the raw assistant content
     * @param userQuery               the original user query (used by the repair prompt)
     * @param requestId               for logging only
     * @param repairCall              optional repair call (returns String / Map / awaitable)
     * @param a2uiEnabled             when false, returns {@code content} immediately
     * @param retryWithoutA2uiCall    optional no-A2UI retry invoked on repair failure
     * @return the (possibly repaired) content; never null when {@code content} is non-null
     */
    public static CompletableFuture<String> finalizeA2uiAssistantContent(
            String content,
            Object userQuery,
            String requestId,
            A2uiRuntimeFinalizer.RepairCall repairCall,
            boolean a2uiEnabled,
            RetryWithoutA2UICall retryWithoutA2uiCall) {
        if (!a2uiEnabled || !A2uiRuntimeFinalizer.shouldFinalizeA2uiContent(content)) {
            return CompletableFuture.completedFuture(content);
        }

        long startedAtNs = System.nanoTime();
        LOG.info("A2UI response finalization started: request_id={} has_tag={}",
                requestId, content != null && content.contains(A2uiParser.A2UI_OPEN_TAG));

        // Fast-path: tagged blocks must be parseable JSON arrays of A2UI messages.
        CompletableFuture<FastPathResult> fastPath = validateParseableTaggedA2uiFastPath(content)
                .handle((result, throwable) -> {
                    if (throwable != null) {
                        return new FastPathResult(false, "exception:" + throwable.getClass().getSimpleName());
                    }
                    return result;
                });

        return fastPath.thenCompose(result -> {
            if (result.valid) {
                LOG.info("A2UI response finalization fast-path schema-valid: request_id={} duration_ms={}",
                        requestId, (System.nanoTime() - startedAtNs) / 1_000_000.0);
                return CompletableFuture.completedFuture(content);
            }
            if ("timeout".equals(result.error)) {
                LOG.warn("A2UI response finalization fast-path validation timed out: "
                                + "request_id={} timeout_s={} duration_ms={}",
                        requestId, FAST_PATH_TIMEOUT_SECONDS,
                        (System.nanoTime() - startedAtNs) / 1_000_000.0);
                return CompletableFuture.completedFuture(a2uiTimeoutFallback(content));
            }
            if (result.error != null) {
                LOG.info("A2UI response finalization fast-path rejected: request_id={} error={}",
                        requestId, result.error);
            }

            CompletableFuture<A2uiRuntimeFinalizer.A2uiFinalizationResult> finalizeChain =
                    A2uiRuntimeFinalizer.finalizeResult(content, userQuery, requestId, repairCall)
                            .orTimeout((long) Math.ceil(FINALIZATION_TIMEOUT_SECONDS), TimeUnit.SECONDS);

            return finalizeChain.handle((finalization, throwable) -> {
                if (throwable instanceof TimeoutException) {
                    LOG.warn("A2UI response finalization timed out: request_id={} timeout_s={} duration_ms={}",
                            requestId, FINALIZATION_TIMEOUT_SECONDS,
                            (System.nanoTime() - startedAtNs) / 1_000_000.0);
                    return a2uiTimeoutFallback(content);
                }
                if (throwable != null) {
                    LOG.error("A2UI response finalization failed: request_id={} error={}",
                            requestId, throwable.toString(), throwable);
                    return content;
                }
                String finalized = finalization.content();
                LOG.info("A2UI response finalization status: request_id={} status={} duration_ms={}",
                        requestId, finalization.status(),
                        (System.nanoTime() - startedAtNs) / 1_000_000.0);
                if (A2uiRuntimeFinalizer.A2uiFinalizationResult.STATUS_REPAIR_FAILED
                        .equals(finalization.status())) {
                    LOG.info("A2UI repair failed, retrying without A2UI: request_id={}", requestId);
                    if (retryWithoutA2uiCall != null) {
                        Object retryResponse = retryWithoutA2uiCall.call(
                                userQuery == null ? "" : String.valueOf(userQuery));
                        String retryContent = awaitContent(retryResponse);
                        if (retryContent != null && !retryContent.isEmpty()) {
                            LOG.info("Retry without A2UI succeeded: request_id={}", requestId);
                            return retryContent;
                        }
                        LOG.info("Retry without A2UI produced empty content: request_id={}", requestId);
                    }
                }
                if (!finalized.equals(content)) {
                    LOG.info("A2UI response finalized: request_id={} changed=true", requestId);
                }
                return finalized;
            }).thenApply(stage -> stage);
        });
    }

    /**
     * Fast-path check: every tagged block in {@code content} must
     * be a JSON array of valid A2UI messages. Mirrors Python's
     * {@code _validate_parseable_tagged_a2ui_fast_path}.
     */
    public static CompletableFuture<FastPathResult> validateParseableTaggedA2uiFastPath(String content) {
        if (!hasParseableTaggedA2uiBlocks(content)) {
            return CompletableFuture.completedFuture(new FastPathResult(false, null));
        }
        return CompletableFuture.supplyAsync(() -> {
            A2uiValidationResult validation = A2uiProtocolSpec.getProtocolSpec().validateResponse(content);
            return new FastPathResult(validation.valid(), validation.error());
        }, A2uiRuntimeFinalizer.DEFAULT_EXECUTOR)
                .orTimeout((long) Math.ceil(FAST_PATH_TIMEOUT_SECONDS), TimeUnit.SECONDS)
                .exceptionally(throwable -> {
                    if (throwable instanceof TimeoutException) {
                        return new FastPathResult(false, "timeout");
                    }
                    LOG.error("A2UI fast-path schema validation failed unexpectedly: error={}",
                            throwable.toString(), throwable);
                    return new FastPathResult(false, String.valueOf(throwable.getMessage()));
                });
    }

    /**
     * Whether every tagged A2UI block in {@code content} parses
     * as a JSON array of A2UI messages. Mirrors Python's
     * {@code _has_parseable_tagged_a2ui_blocks}.
     */
    public static boolean hasParseableTaggedA2uiBlocks(String content) {
        if (content == null) {
            return false;
        }
        List<int[]> blocks = A2uiParser.iterTaggedBlockBodies(content);
        if (blocks.isEmpty()) {
            return false;
        }
        for (int[] block : blocks) {
            // block = [index, bodyStart, (end)]
            int bodyStart = block[1];
            int bodyEnd = block.length > 2 ? block[2] : content.length();
            String body = content.substring(bodyStart, bodyEnd).strip();
            try {
                Object parsed = MiniJsonReader.read(body);
                if (A2uiParser.coerceMessageList(parsed) == null) {
                    return false;
                }
            } catch (RuntimeException notJson) {
                return false;
            }
        }
        return true;
    }

    /**
     * A2UI timeout fallback: try the text-channel formatter, else
     * strip tagged blocks, else emit a Chinese default.
     */
    static String a2uiTimeoutFallback(String content) {
        try {
            String readable = A2uiProtocolSpec.getProtocolSpec().formatForTextChannel(content);
            if (readable != null && !readable.isEmpty()) {
                return readable;
            }
        } catch (RuntimeException exc) {
            LOG.error("A2UI timeout fallback formatting failed: error={}", exc.toString(), exc);
        }
        String stripped = A2uiParser.stripTaggedA2uiBlocks(content == null ? "" : content);
        if (stripped != null && !stripped.isEmpty()) {
            return stripped;
        }
        return "A2UI 界面生成超时，请重试或改用普通文本结果。";
    }

    /**
     * Coerce a possibly-awaitable retry response into a String.
     * Mirrors Python's {@code _coerce_model_message_content}.
     */
    private static String awaitContent(Object response) {
        if (response == null) {
            return "";
        }
        if (response instanceof CompletableFuture<?> future) {
            try {
                Object resolved = future.get(5, TimeUnit.SECONDS);
                return A2uiRuntimeFinalizer.coerceContent(resolved);
            } catch (Exception exc) {
                LOG.error("Retry without A2UI future did not complete: error={}", exc.toString(), exc);
                return "";
            }
        }
        if (response instanceof CompletionStage<?> stage) {
            try {
                Object resolved = stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
                return A2uiRuntimeFinalizer.coerceContent(resolved);
            } catch (Exception exc) {
                LOG.error("Retry without A2UI stage did not complete: error={}", exc.toString(), exc);
                return "";
            }
        }
        return A2uiRuntimeFinalizer.coerceContent(response);
    }

    /**
     * Result of a fast-path check.
     */
    public record FastPathResult(boolean valid, String error) {
    }
}

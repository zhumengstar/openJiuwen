/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui.runtime;

import com.openjiuwen.swarm.server.runtime.a2ui.A2uiParser;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiProtocolSpec;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTypes.A2uiValidationResult;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;

/**
 * Final validation and repair for model-emitted A2UI responses.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/a2ui/runtime/finalizer.py}.
 * The class is the entry point used by the response-finalization
 * orchestrator: callers hand off the raw content, and receive
 * either a valid repaired block, a "skipped" / "valid" fast-path,
 * or a "repair_failed" payload with the last validation error
 * attached.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>{@link A2uiFinalizationResult} — Java record replacing
 *       Python's {@code @dataclass(frozen=True)}.</li>
 *   <li>The async repair chain is real: each iteration awaits
 *       the repair callback and re-validates; the final failure
 *       path emits a friendly fallback via
 *       {@link A2uiProtocolSpec#formatForTextChannel(String)}.</li>
 *   <li>The repair callback may return a synchronous value
 *       (String / Map / SDK message) or a {@link CompletableFuture}
 *       that completes with the same. This mirrors Python's
 *       {@code Callable[[str], Any]} + {@code inspect.isawaitable}.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class A2uiRuntimeFinalizer {

    private static final Logger LOG = LoggerFactory.getLogger(A2uiRuntimeFinalizer.class);

    /** Protocol-line detector used by {@link #hasA2uiProtocolMarker(String)}. */
    private static final Pattern A2UI_PROTOCOL_LINE_RE = Pattern.compile(
            "(?im)^\\s*(?:[\\[{,]\\s*)*\"?(?:beginRendering|surfaceUpdate|dataModelUpdate|deleteSurface)\"?\\s*(?::|$)");

    /** Default maximum repair attempts; mirrors Python's default. */
    public static final int DEFAULT_MAX_REPAIR_ATTEMPTS = 2;

    private A2uiRuntimeFinalizer() {
    }

    /**
     * Functional shape of a repair call: takes a prompt and returns
     * either a synchronous response (String / Map / SDK message) or
     * a {@link CompletableFuture} that completes with the same.
     */
    @FunctionalInterface
    public interface RepairCall {
        Object call(String prompt);
    }

    /**
     * Structured finalization result for retry decisions. Mirrors
     * Python's {@code A2UIFinalizationResult}.
     */
    public record A2uiFinalizationResult(String content, String status, String validationError) {

        public static final String STATUS_SKIPPED = "skipped";
        public static final String STATUS_VALID = "valid";
        public static final String STATUS_REPAIRED = "repaired";
        public static final String STATUS_REPAIR_FAILED = "repair_failed";

        public static A2uiFinalizationResult skipped(String content) {
            return new A2uiFinalizationResult(content, STATUS_SKIPPED, null);
        }

        public static A2uiFinalizationResult valid(String content) {
            return new A2uiFinalizationResult(content, STATUS_VALID, null);
        }

        public static A2uiFinalizationResult repaired(String content) {
            return new A2uiFinalizationResult(content, STATUS_REPAIRED, null);
        }

        public static A2uiFinalizationResult repairFailed(String content, String validationError) {
            return new A2uiFinalizationResult(content, STATUS_REPAIR_FAILED, validationError);
        }
    }

    /**
     * Return {@code true} when {@code content} looks like an A2UI
     * payload or fragment. Mirrors Python's
     * {@code has_a2ui_protocol_marker}.
     */
    public static boolean hasA2uiProtocolMarker(String content) {
        String text = content == null ? "" : content;
        if (text.contains(A2uiParser.A2UI_OPEN_TAG)) {
            return true;
        }
        return A2UI_PROTOCOL_LINE_RE.matcher(text).find();
    }

    /**
     * Return {@code true} when the response should enter A2UI
     * validation/repair. Mirrors Python's
     * {@code should_finalize_a2ui_content}.
     */
    public static boolean shouldFinalizeA2uiContent(String content) {
        return content != null && hasA2uiProtocolMarker(content);
    }

    /**
     * Validate, repair, or safely degrade a complete assistant
     * response. Mirrors Python's
     * {@code A2UIResponseFinalizer.finalize}.
     */
    public static CompletableFuture<String> finalize(
            String content,
            Object userQuery,
            String requestId,
            RepairCall repairCall) {
        return finalizeResult(content, userQuery, requestId, repairCall,
                DEFAULT_MAX_REPAIR_ATTEMPTS)
                .thenApply(A2uiFinalizationResult::content);
    }

    /**
     * Async finalization returning the structured result. Mirrors
     * Python's
     * {@code A2UIResponseFinalizer.finalize_result}.
     */
    public static CompletableFuture<A2uiFinalizationResult> finalizeResult(
            String content,
            Object userQuery,
            String requestId,
            RepairCall repairCall) {
        return finalizeResult(content, userQuery, requestId, repairCall,
                DEFAULT_MAX_REPAIR_ATTEMPTS);
    }

    /**
     * Async finalization with explicit {@code maxRepairAttempts}.
     */
    public static CompletableFuture<A2uiFinalizationResult> finalizeResult(
            String content,
            Object userQuery,
            String requestId,
            RepairCall repairCall,
            int maxRepairAttempts) {
        if (!shouldFinalizeA2uiContent(content)) {
            return CompletableFuture.completedFuture(A2uiFinalizationResult.skipped(content));
        }
        A2uiProtocolSpec spec = A2uiProtocolSpec.getProtocolSpec();
        long startedAtNs = System.nanoTime();
        LOG.info("A2UI finalizer validating: request_id={} content_chars={}",
                requestId, content == null ? 0 : content.length());
        A2uiValidationResult validation = spec.validateResponse(content);
        LOG.info("A2UI finalizer validation complete: request_id={} valid={} duration_ms={}",
                requestId, validation.valid(),
                (System.nanoTime() - startedAtNs) / 1_000_000.0);

        String lastError;
        if (validation.valid()) {
            if (content.contains(A2uiParser.A2UI_OPEN_TAG)
                    || spec.mayContainA2uiContent(content)) {
                return CompletableFuture.completedFuture(A2uiFinalizationResult.valid(content));
            }
            lastError = "A2UI-like content was emitted without a valid <a2ui_message> block "
                    + "or raw A2UI JSON message list.";
        } else {
            lastError = validation.error();
        }

        if (repairCall == null) {
            return CompletableFuture.completedFuture(
                    A2uiFinalizationResult.repairFailed(a2uiFailureText(content, lastError), lastError));
        }

        return runRepairChain(content, userQuery, requestId, repairCall,
                lastError, maxRepairAttempts);
    }

    private static CompletableFuture<A2uiFinalizationResult> runRepairChain(
            String initialContent,
            Object userQuery,
            String requestId,
            RepairCall repairCall,
            String initialError,
            int maxRepairAttempts) {
        RepairState state = new RepairState(initialContent, initialError);
        CompletableFuture<RepairState> chain = CompletableFuture.completedFuture(state);
        for (int attempt = 1; attempt <= maxRepairAttempts; attempt++) {
            final int attemptIndex = attempt;
            chain = chain.thenCompose(prev -> {
                if (prev == null) {
                    return CompletableFuture.completedFuture(prev);
                }
                LOG.info("A2UI finalizer repair attempt started: request_id={} attempt={}",
                        requestId, attemptIndex);
                String prompt = A2uiProtocolSpec.getProtocolSpec().buildRepairPrompt(
                        prev.content, prev.lastError,
                        userQuery == null ? "" : String.valueOf(userQuery));
                Object response = repairCall.call(prompt);
                return awaitContent(response).thenApply(repairedContent -> {
                    A2uiValidationResult retry = A2uiProtocolSpec.getProtocolSpec()
                            .validateResponse(repairedContent);
                    LOG.info("A2UI finalizer repair attempt complete: request_id={} attempt={} valid={}",
                            requestId, attemptIndex, retry.valid());
                    if (retry.valid()) {
                        return new RepairState(repairedContent, null, true);
                    }
                    return new RepairState(repairedContent, retry.error(), false);
                });
            });
        }
        return chain.thenApply(finalState -> {
            if (finalState == null) {
                return A2uiFinalizationResult.skipped(initialContent);
            }
            if (finalState.repaired) {
                return A2uiFinalizationResult.repaired(finalState.content);
            }
            String err = finalState.lastError == null ? "unknown" : finalState.lastError;
            return A2uiFinalizationResult.repairFailed(
                    a2uiFailureText(finalState.content, err), err);
        });
    }

    private static final class RepairState {
        final String content;
        final String lastError;
        final boolean repaired;

        RepairState(String content, String lastError) {
            this(content, lastError, false);
        }

        RepairState(String content, String lastError, boolean repaired) {
            this.content = content;
            this.lastError = lastError;
            this.repaired = repaired;
        }
    }

    /**
     * Coerce a possibly-awaitable repair-call response into a
     * {@link CompletableFuture}{@code <String>}. Mirrors Python's
     * {@code _coerce_model_message_content} + {@code inspect.isawaitable}.
     */
    private static CompletableFuture<String> awaitContent(Object response) {
        if (response == null) {
            return CompletableFuture.completedFuture("");
        }
        if (response instanceof CompletableFuture<?> future) {
            return future.thenApply(A2uiRuntimeFinalizer::coerceContent);
        }
        if (response instanceof CompletionStage<?> stage) {
            return stage.thenApply(A2uiRuntimeFinalizer::coerceContent)
                    .toCompletableFuture();
        }
        return CompletableFuture.completedFuture(coerceContent(response));
    }

    /**
     * Best-effort extraction of the string content from a
     * model-message-like value. Mirrors Python's
     * {@code _coerce_model_message_content}.
     */
    static String coerceContent(Object message) {
        if (message == null) {
            return "";
        }
        if (message instanceof String s) {
            return s;
        }
        if (message instanceof java.util.Map<?, ?> map) {
            Object value = map.get("content");
            if (value == null) {
                value = map.get("output");
            }
            if (value == null) {
                return "";
            }
            return value instanceof String s ? s : String.valueOf(value);
        }
        Object viaGetter = readGetter(message, "getContent");
        if (viaGetter instanceof String s) {
            return s;
        }
        Object viaOutput = readGetter(message, "getOutput");
        if (viaOutput instanceof String s) {
            return s;
        }
        return String.valueOf(message);
    }

    private static Object readGetter(Object target, String name) {
        try {
            return target.getClass().getMethod(name).invoke(target);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    /**
     * Render a user-friendly fallback for repair failures. Mirrors
     * Python's {@code _a2ui_failure_text}.
     */
    private static String a2uiFailureText(String content, String validationError) {
        A2uiProtocolSpec spec = A2uiProtocolSpec.getProtocolSpec();
        try {
            String readable = spec.formatForTextChannel(content);
            if (readable != null && !readable.isEmpty()) {
                return readable;
            }
        } catch (RuntimeException ignored) {
            // fall through to the friendly default
        }
        return "界面内容生成失败，请重试或换一种方式描述你的需求。";
    }

    /**
     * Shared executor for callers that want fire-and-forget.
     * Reserved for future use; current public API is executor-free
     * (uses {@link CompletableFuture#completedFuture(Object)} +
     * {@link CompletableFuture#thenCompose(java.util.function.Function)}).
     */
    public static final Executor DEFAULT_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "a2ui-finalizer");
        t.setDaemon(true);
        return t;
    });
}

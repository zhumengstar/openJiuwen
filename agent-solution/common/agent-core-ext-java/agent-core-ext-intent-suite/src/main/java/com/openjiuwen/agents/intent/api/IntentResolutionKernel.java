/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.api;

import com.openjiuwen.agents.intent.exception.IntentMatchException;
import com.openjiuwen.agents.intent.model.A2ADelegateArguments;
import com.openjiuwen.agents.intent.model.FinishAction;
import com.openjiuwen.agents.intent.model.InitializedIntents;
import com.openjiuwen.agents.intent.model.IntentAction;
import com.openjiuwen.agents.intent.model.IntentCatalogSnapshot;
import com.openjiuwen.agents.intent.model.IntentDecision;
import com.openjiuwen.agents.intent.model.IntentDecisionStatus;
import com.openjiuwen.agents.intent.model.IntentDefinition;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.agents.intent.model.InvokeToolAction;
import com.openjiuwen.agents.intent.model.ReturnAction;
import com.openjiuwen.agents.intent.result.A2ADelegateIntentResultFunction;
import com.openjiuwen.agents.intent.spi.IntentMatcher;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/**
 * Internal resolution collaborator shared by the Tool and fast path.
 * Kept in the api package to preserve the context's package-private mutation boundary.
 * This is not a business invocation API.
 *
 * @since 0.1.1
 */
public final class IntentResolutionKernel {
    private static final Logger log = LoggerFactory.getLogger(IntentResolutionKernel.class);
    private static final String INTENT_TOOL_NAME = "intent_match";
    private static final String SESSION_ID_KWARG = IntentSuite.SESSION_ID_KWARG;

    /**
     * Resolves against the supplied immutable snapshot without reading another catalog.
     *
     * @param config routing configuration
     * @param snapshot immutable initialized intent catalog snapshot
     * @param matcher intent matcher used to resolve a business task
     * @param inputs tool inputs containing the semantic to resolve
     * @param kwargs execution metadata including session and conversation context
     * @return intent decision resolved against the supplied snapshot
     */
    public IntentDecision resolve(IntentSuiteConfig config, IntentCatalogSnapshot snapshot, IntentMatcher matcher,
            Map<String, Object> inputs, Map<String, Object> kwargs) {
        String sessionId = sessionId(kwargs);
        IntentExecutionContext context;
        try {
            context = IntentExecutionContext.create(config, snapshot, inputs, kwargs);
        } catch (IllegalArgumentException | NullPointerException exception) {
            log.info("Intent resolution rejected invalid input sessionId={} catalogVersion={}", sessionId,
                    snapshot.version());
            return failed(null, "intent call inputs are invalid");
        }
        log.info("Intent resolution started sessionId={} catalogVersion={} candidates={} fallback={} semanticLength={}",
                sessionId, snapshot.version(), snapshot.initializedIntents().matchableIntents().size(),
                snapshot.initializedIntents().fallback() != null, context.routingSemantic().length());

        // FutureTask runs the extension inline and republishes its unchecked failures as
        // ExecutionException, which keeps SPI defects mappable without catching RuntimeException.
        // get() cannot block after run() completed, so the InterruptedException branch is only
        // required by the checked signature and is unreachable at runtime.
        List<IntentDefinition> matched;
        FutureTask<List<IntentDefinition>> matching = new FutureTask<>(() -> Optional.ofNullable(matcher.match(context))
                .orElseThrow(() -> new IntentMatchException("matcher result must not be null")));
        matching.run();
        try {
            matched = matching.get();
        } catch (InterruptedException exception) {
            log.warn("Intent matching interrupted sessionId={} catalogVersion={}", sessionId, snapshot.version(),
                    exception);
            return failed(null, "intent matching failed");
        } catch (ExecutionException exception) {
            Throwable cause = executionCause(exception);
            log.warn("Intent matching failed sessionId={} catalogVersion={} failureType={}", sessionId,
                    snapshot.version(), cause.getClass().getSimpleName());
            return failed(null, "intent matching failed");
        }
        return resolveMatched(context, matched, sessionId);
    }

    private IntentDecision resolveMatched(IntentExecutionContext context, List<IntentDefinition> matched,
            String sessionId) {
        IntentCatalogSnapshot snapshot = context.catalogSnapshot();
        if (matched.size() > context.config().maxCandidates()
                || !isValidMatch(matched, snapshot.initializedIntents())) {
            log.warn("Intent matcher returned an intent outside the catalog sessionId={} catalogVersion={}", sessionId,
                    snapshot.version());
            return failed(null, "intent matching result is invalid");
        }

        if (matched.size() > 1) {
            if (matched.stream()
                    .anyMatch(intent -> !(intent.resultFunction() instanceof A2ADelegateIntentResultFunction)
                            || !(intent.resultArguments() instanceof A2ADelegateArguments))) {
                return failed(null, "multiple candidates require standard A2A result bindings");
            }
            return new IntentDecision(IntentDecisionStatus.AMBIGUOUS, null, null, null, matched);
        }
        IntentDefinition selected = matched.isEmpty() ? snapshot.initializedIntents().fallback() : matched.get(0);
        if (selected == null) {
            log.info("Intent resolution completed sessionId={} status={} catalogVersion={}", sessionId,
                    IntentDecisionStatus.UNMATCHED, snapshot.version());
            return new IntentDecision(IntentDecisionStatus.UNMATCHED, null, null, "no intent matched");
        }
        IntentDecisionStatus status = !matched.isEmpty() ? IntentDecisionStatus.MATCHED : IntentDecisionStatus.FALLBACK;
        log.info("Intent selected sessionId={} status={} intentId={} catalogVersion={}", sessionId, status,
                selected.id(), snapshot.version());
        context.select(selected);
        return applyResultFunction(status, selected, context, sessionId);
    }

    private IntentDecision applyResultFunction(IntentDecisionStatus status, IntentDefinition selected,
            IntentExecutionContext context, String sessionId) {
        // Same inline FutureTask boundary as resolve(): see the comment there before changing it.
        FutureTask<IntentAction> generation = new FutureTask<>(() -> selected.resultFunction().apply(context));
        generation.run();
        try {
            IntentAction action = generation.get();
            if (!isValidAction(action)) {
                log.warn("Intent result function returned invalid action sessionId={} intentId={}", sessionId,
                        selected.id());
                return failed(selected.id(), "intent action is invalid");
            }
            log.info("Intent result function completed sessionId={} intentId={} actionType={}", sessionId,
                    selected.id(), action.getClass().getSimpleName());
            return new IntentDecision(status, selected.id(), action, null);
        } catch (InterruptedException exception) {
            log.warn("Intent result function interrupted sessionId={} intentId={}", sessionId, selected.id(),
                    exception);
            return failed(selected.id(), "intent result function failed");
        } catch (ExecutionException exception) {
            Throwable cause = executionCause(exception);
            log.warn("Intent result function failed sessionId={} intentId={} failureType={}", sessionId, selected.id(),
                    cause.getClass().getSimpleName());
            return failed(selected.id(), "intent result function failed");
        }
    }

    private static String sessionId(Map<String, Object> kwargs) {
        if (kwargs == null) {
            return "";
        }
        return kwargs.get(SESSION_ID_KWARG) instanceof String value ? value : "";
    }

    private static Throwable executionCause(ExecutionException exception) {
        Throwable cause = exception.getCause() != null ? exception.getCause() : exception;
        if (cause instanceof Error error) {
            throw error;
        }
        return cause;
    }

    private static boolean isValidMatch(List<IntentDefinition> matched, InitializedIntents intents) {
        Set<String> ids = new HashSet<>();
        for (IntentDefinition selected : matched) {
            if (selected == null || !ids.add(selected.id())
                    || intents.matchableIntents().stream().noneMatch(candidate -> candidate == selected)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Generates an action from a previously validated candidate snapshot, without matching again.
     *
     * @param config routing configuration
     * @param selected candidate reconstructed from the saved binding
     * @param semantic original task expression
     * @return decision carrying the selected action or a generation failure
     */
    public IntentDecision resolveSelected(IntentSuiteConfig config, IntentDefinition selected, String semantic) {
        IntentCatalogSnapshot snapshot = new IntentCatalogSnapshot(0, new InitializedIntents(List.of(selected), null));
        IntentExecutionContext context = IntentExecutionContext.create(config, snapshot, Map.of("semantic", semantic),
                Map.of());
        context.select(selected);
        return applyResultFunction(IntentDecisionStatus.MATCHED, selected, context, "");
    }

    private static boolean isValidAction(IntentAction action) {
        if (action instanceof ReturnAction returnAction) {
            return !(returnAction.result() instanceof Throwable);
        }
        if (action instanceof FinishAction finishAction) {
            return !(finishAction.result() instanceof Throwable) && finishAction.output() != null
                    && !finishAction.output().isBlank();
        }
        if (action instanceof InvokeToolAction invokeAction) {
            return invokeAction.toolName() != null && !invokeAction.toolName().isBlank()
                    && !INTENT_TOOL_NAME.equals(invokeAction.toolName()) && invokeAction.arguments() != null;
        }
        return false;
    }

    private static IntentDecision failed(String intentId, String message) {
        return new IntentDecision(IntentDecisionStatus.FAILED, intentId, null, message);
    }
}

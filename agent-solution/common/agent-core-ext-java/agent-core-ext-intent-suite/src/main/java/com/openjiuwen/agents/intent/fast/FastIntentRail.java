/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.fast;

import com.openjiuwen.agents.intent.api.IntentResolutionKernel;
import com.openjiuwen.agents.intent.api.IntentSuite;
import com.openjiuwen.agents.intent.model.FinishAction;
import com.openjiuwen.agents.intent.model.IntentCatalogSnapshot;
import com.openjiuwen.agents.intent.model.IntentDecision;
import com.openjiuwen.agents.intent.model.InvokeToolAction;
import com.openjiuwen.agents.intent.model.ProjectedMessage;
import com.openjiuwen.agents.intent.model.ReturnAction;
import com.openjiuwen.agents.intent.model.TaskCountContext;
import com.openjiuwen.agents.intent.model.TaskCountDecision;
import com.openjiuwen.agents.intent.spi.IntentMatcher;
import com.openjiuwen.agents.intent.spi.TaskCountRecognizer;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/**
 * Model-boundary fast intent selection. Stateless across invocations.
 *
 * @since 0.1.1
 */
public final class FastIntentRail extends AgentRail {
    /**
     * Callback order used by this fast-intent Rail.
     */
    public static final int PRIORITY = -1000;
    private static final int MAX_PROJECTED_MESSAGES = 20;
    private static final int MAX_PROJECTED_MESSAGE_CHARS = 4000;
    private static final Logger LOG = LoggerFactory.getLogger(FastIntentRail.class);

    private final IntentSuite suite;
    private final FastIntentConfig config;
    private final TaskCountRecognizer recognizer;
    private final IntentMatcher matcher;

    public FastIntentRail(IntentSuite suite, FastIntentConfig config, TaskCountRecognizer recognizer,
            IntentMatcher matcher) {
        this.suite = suite;
        this.config = config;
        this.recognizer = recognizer;
        this.matcher = matcher;
    }

    @Override
    public int getPriority() {
        return PRIORITY;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext context) {
        Optional<FastIntentInvocationState> invocationState = FastIntentInvocationState.from(context);
        if (!config.enabled() || invocationState.isEmpty() || !(context.getInputs() instanceof ModelCallInputs inputs)
                || context.hasForceFinishRequest()) {
            return;
        }
        FastIntentInvocationState state = invocationState.orElseThrow();
        restoreQuery(context, inputs, state);
        if (!state.beginAttempt()) {
            return;
        }
        String sessionId = context.getSession() == null ? "" : context.getSession().getSessionId();
        Optional<TaskCountDecision> count = recognizeTaskCount(inputs, state, sessionId);
        if (count.isEmpty() || count.orElseThrow() != TaskCountDecision.SINGLE) {
            return;
        }
        IntentCatalogSnapshot snapshot = suite.snapshot();
        if (snapshot.version() <= 0) {
            context.requestForceFinish(FastIntentResultRail.failure("FAST_INTENT_CATALOG_UNINITIALIZED"));
            return;
        }
        Map<String, Object> kwargs = new LinkedHashMap<>();
        kwargs.put("sessionId", sessionId);
        kwargs.put("session", context.getSession());
        kwargs.put("context", context.getContext());
        IntentDecision decision = new IntentResolutionKernel().resolve(suite.config(), snapshot, matcher,
                Map.of("semantic", state.currentUserQuery()), kwargs);
        LOG.info("Fast intent decision sessionId={} matcherType={} catalogVersion={} intentId={} status={}", sessionId,
                matcher.getClass().getSimpleName(), snapshot.version(), decision.intentId(), decision.status());
        apply(context, inputs, state, snapshot, decision);
    }

    private Optional<TaskCountDecision> recognizeTaskCount(ModelCallInputs inputs, FastIntentInvocationState state,
            String sessionId) {
        long start = System.nanoTime();
        // Run the pluggable recognizer inline while normalizing checked and unchecked SPI failures.
        FutureTask<TaskCountDecision> recognition = new FutureTask<>(() -> recognizer
                .recognize(new TaskCountContext(state.currentUserQuery(), businessMessages(inputs.getMessages()),
                        sessionId, Map.of("invocationKind", state.kind().name()))));
        recognition.run();
        try {
            TaskCountDecision count = recognition.get();
            LOG.info("Fast intent attempted sessionId={} kind={} count={} elapsedNanos={}", sessionId, state.kind(),
                    count, System.nanoTime() - start);
            return Optional.ofNullable(count);
        } catch (InterruptedException exception) {
            LOG.warn("Fast intent task-count interrupted sessionId={}", sessionId, exception);
        } catch (ExecutionException exception) {
            Throwable cause = executionCause(exception);
            LOG.info("Fast intent task-count failed sessionId={} failureType={}", sessionId,
                    cause.getClass().getSimpleName());
        }
        return Optional.empty();
    }

    private static void restoreQuery(AgentCallbackContext context, ModelCallInputs inputs,
            FastIntentInvocationState state) {
        if (!state.restoreQueryOnce()) {
            return;
        }
        UserMessage message = new UserMessage(state.currentUserQuery());
        inputs.getMessages().add(message);
        if (context.getContext() != null) {
            context.getContext().addMessages(message);
        }
    }

    private void apply(AgentCallbackContext context, ModelCallInputs inputs, FastIntentInvocationState state,
            IntentCatalogSnapshot snapshot, IntentDecision decision) {
        if (decision.action() instanceof InvokeToolAction action) {
            if (!"a2a_delegate".equals(action.toolName()) || !(context.getAgent() instanceof ReActAgent agent)) {
                context.requestForceFinish(FastIntentResultRail.failure("FAST_INTENT_UNSUPPORTED_ACTION"));
                return;
            }
            Model model;
            try {
                model = agent.getLlm();
            } catch (IllegalStateException exception) {
                if (!(agent.getConfig() instanceof ReActAgentConfig reactConfig)
                        || reactConfig.getModelClientConfig() != null) {
                    throw exception;
                }
                model = null;
            }
            if (model == null) {
                context.requestForceFinish(FastIntentResultRail.failure("FAST_INTENT_MODEL_MISSING"));
                return;
            }
            String id = config.syntheticToolCallPrefix() + UUID.randomUUID();
            try {
                state.register(id, decision.intentId());
            } catch (IllegalStateException exception) {
                context.requestForceFinish(FastIntentResultRail.failure(exception.getMessage()));
                return;
            }
            if (!(model instanceof FastIntentModelBridge)) {
                agent.setLlm(new FastIntentModelBridge(model));
            }
            inputs.getMessages().add(new FastIntentDirectiveMessage(
                    new FastIntentDirective(id, snapshot.version(), decision.intentId(), action, state)));
        } else if (decision.action() instanceof FinishAction finish) {
            Map<String, Object> answer = FastIntentResultRail.answer(finish.result());
            answer.put("output", finish.output());
            context.requestForceFinish(answer);
        } else if (decision.action() instanceof ReturnAction result) {
            context.requestForceFinish(FastIntentResultRail.answer(result.result()));
        } else {
            context.requestForceFinish(FastIntentResultRail.failure("FAST_INTENT_" + decision.status().name()));
        }
    }

    private static List<ProjectedMessage> businessMessages(List<Object> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        List<ProjectedMessage> result = new ArrayList<>();
        for (Object value : messages) {
            if (!(value instanceof BaseMessage message) || !(message.getContent() instanceof String text)
                    || text.isBlank() || !("user".equals(message.getRole()) || "assistant".equals(message.getRole()))) {
                continue;
            }
            if (message instanceof AssistantMessage assistant && assistant.getToolCalls() != null
                    && !assistant.getToolCalls().isEmpty()) {
                continue;
            }
            result.add(new ProjectedMessage(message.getRole(), truncateProjectedMessage(text)));
        }
        int fromIndex = Math.max(0, result.size() - MAX_PROJECTED_MESSAGES);
        return List.copyOf(result.subList(fromIndex, result.size()));
    }

    private static String truncateProjectedMessage(String text) {
        int end = Math.min(text.length(), MAX_PROJECTED_MESSAGE_CHARS);
        if (end > 0 && end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))
                && Character.isLowSurrogate(text.charAt(end))) {
            end--;
        }
        return text.substring(0, end);
    }

    private static Throwable executionCause(ExecutionException exception) {
        Throwable cause = exception.getCause() != null ? exception.getCause() : exception;
        if (cause instanceof Error error) {
            throw error;
        }
        return cause;
    }
}

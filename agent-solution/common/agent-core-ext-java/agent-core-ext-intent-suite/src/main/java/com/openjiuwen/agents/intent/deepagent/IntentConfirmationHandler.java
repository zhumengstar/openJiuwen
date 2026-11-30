/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.deepagent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agents.intent.api.IntentResolutionKernel;
import com.openjiuwen.agents.intent.model.IntentDecision;
import com.openjiuwen.agents.intent.model.IntentDecisionStatus;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.agents.intent.model.InvokeToolAction;
import com.openjiuwen.agents.intent.model.ReturnAction;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.interrupt.AskUserRail.AskUserRequest;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Owns candidate state and selection within the existing Session/tool interruption lifecycle. */
final class IntentConfirmationHandler {
    private static final String STATE_KEY = "intent_suite.pending_selection";
    private static final ObjectMapper JSON = new ObjectMapper();

    private IntentConfirmationHandler() {
    }

    static Optional<PendingIntentSelection> pending(AgentCallbackContext context) {
        if (context.getSession() == null) {
            return Optional.empty();
        }
        Object raw = context.getSession().getState(STATE_KEY);
        if (raw == null || "".equals(raw)) {
            return Optional.empty();
        }
        if (!(raw instanceof String value)) {
            throw new IllegalArgumentException("intent selection checkpoint is invalid");
        }
        try {
            PendingIntentSelection state = JSON.readValue(value, PendingIntentSelection.class);
            if (state == null) {
                throw new IllegalArgumentException("intent selection checkpoint is invalid");
            }
            return Optional.of(state);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("intent selection checkpoint is invalid", exception);
        }
    }

    static void save(AgentCallbackContext context, PendingIntentSelection state) {
        if (context.getSession() == null) {
            throw new IllegalArgumentException("intent selection requires a Session");
        }
        try {
            context.getSession().updateState(Map.of(STATE_KEY, JSON.writeValueAsString(state)));
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("intent selection checkpoint cannot be encoded", exception);
        }
    }

    static void clear(AgentCallbackContext context) {
        if (context.getSession() != null) {
            context.getSession().updateState(Map.of(STATE_KEY, ""));
        }
    }

    static IntentDecision begin(AgentCallbackContext context, IntentDecision decision, String semantic,
            IntentSuiteConfig config) {
        if (decision.candidates().size() < 2) {
            throw new IllegalArgumentException("ambiguous decision must carry at least 2 candidates");
        }
        ToolCallInputs inputs = requireToolInputs(context);
        String callId = requireCallId(inputs);
        PendingIntentSelection.Phase phase = PendingIntentSelection.Phase.WAITING_USER;
        if (config.disambiguationStrategy() == IntentSuiteConfig.DisambiguationStrategy.MODEL) {
            phase = PendingIntentSelection.Phase.WAITING_MODEL;
        }
        PendingIntentSelection state = new PendingIntentSelection(callId, "", semantic,
                decision.candidates().stream().map(PendingIntentSelection.Candidate::from).toList(), phase,
                UUID.randomUUID().toString());
        save(context, state);
        if (phase == PendingIntentSelection.Phase.WAITING_USER) {
            askUser(context, state);
        }
        return new IntentDecision(IntentDecisionStatus.AMBIGUOUS, null,
                new ReturnAction(
                        Map.of("confirmationId", state.confirmationId(), "candidates", visibleCandidates(state))),
                "Submit an intent_match selection, or unable if the original task does not identify one candidate.");
    }

    static IntentDecision select(AgentCallbackContext context, PendingIntentSelection state,
            Map<String, Object> arguments, IntentSuiteConfig config) {
        ToolCallInputs inputs = requireToolInputs(context);
        String callId = requireCallId(inputs);
        Object answer;
        if (state.phase() == PendingIntentSelection.Phase.WAITING_USER) {
            if (!state.executionToolCallId().equals(callId)) {
                throw new IllegalArgumentException("selection does not belong to the interrupted ToolCall");
            }
            answer = resumeInput(context, callId);
            if (answer == null) {
                throw new IllegalArgumentException("selection requires the original tool resume input");
            }
        } else if (state.phase() == PendingIntentSelection.Phase.WAITING_MODEL) {
            if (state.originalToolCallId().equals(callId)) {
                throw new IllegalArgumentException("expected a new intent_match selection ToolCall");
            }
            for (String key : List.of("selection", "unable")) {
                if (arguments.get(key) instanceof Map<?, ?> value && value.containsKey("confirmationId")
                        && !state.confirmationId().equals(value.get("confirmationId"))) {
                    throw new IllegalArgumentException("selection format or confirmationId is invalid");
                }
            }
            answer = arguments.get("selection");
            if (!arguments.keySet().equals(Set.of("selection")) || !(answer instanceof Map<?, ?> choice)
                    || !choice.keySet().equals(Set.of("intentId", "confirmationId"))
                    || !(choice.get("intentId") instanceof String id) || id.isBlank()
                    || state.candidates().stream().noneMatch(candidate -> candidate.id().equals(id))) {
                askUser(context, state);
            }
        } else {
            throw new IllegalArgumentException("intent selection has already been consumed");
        }
        String id = selectedId(answer, state);
        if (id.isEmpty()) {
            PendingIntentSelection refreshed = state.withConfirmation(UUID.randomUUID().toString());
            save(context, refreshed);
            ask(context, refreshed);
        }
        return selectCandidate(context, state, id, config);
    }

    static void askUser(AgentCallbackContext context, PendingIntentSelection state) {
        String callId = requireCallId(requireToolInputs(context));
        if (state.phase() == PendingIntentSelection.Phase.WAITING_MODEL && state.originalToolCallId().equals(callId)) {
            throw new IllegalArgumentException("cannot wait on a completed intent matching call");
        }
        PendingIntentSelection waiting = state.waitingForUser(callId);
        save(context, waiting);
        ask(context, waiting);
    }

    private static IntentDecision selectCandidate(AgentCallbackContext context, PendingIntentSelection state, String id,
            IntentSuiteConfig config) {
        PendingIntentSelection.Candidate candidate = state.candidates().stream().filter(item -> item.id().equals(id))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("intentId is outside the original candidates"));
        IntentDecision decision = new IntentResolutionKernel().resolveSelected(config, candidate.definition(),
                state.semantic());
        if (!(decision.action() instanceof InvokeToolAction)) {
            throw new IllegalArgumentException("selected intent action could not be restored");
        }
        String callId = requireCallId(requireToolInputs(context));
        save(context, state.selected(callId));
        // This callback's extra is a private copy. Remote-result resumes must retain their input.
        context.getExtra().remove(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.RESUME_USER_INPUT_KEY);
        return decision;
    }

    private static String selectedId(Object answer, PendingIntentSelection state) {
        if (answer instanceof Map<?, ?> structured) {
            return structuredId(structured, state);
        }
        if (!(answer instanceof String text)) {
            throw new IllegalArgumentException("selection must be text or an object");
        }
        text = text.strip();
        if (text.startsWith("{") || text.startsWith("[")) {
            try {
                Object decoded = JSON.readValue(text, Object.class);
                if (decoded instanceof Map<?, ?> structured) {
                    return structuredId(structured, state);
                }
                return "";
            } catch (JsonProcessingException exception) {
                return "";
            }
        }
        text = text.replaceFirst("[。.]$", "").strip();
        if (text.matches("第[一二三四五六七八九十]个")) {
            text = String.valueOf("一二三四五六七八九十".indexOf(text.charAt(1)) + 1);
        }
        if (text.matches("[0-9]+")) {
            try {
                int index = Integer.parseInt(text) - 1;
                return index >= 0 && index < state.candidates().size() ? state.candidates().get(index).id() : "";
            } catch (NumberFormatException exception) {
                return "";
            }
        }
        String value = text;
        return state.candidates().stream().filter(item -> item.id().equals(value))
                .map(PendingIntentSelection.Candidate::id).findFirst().orElse("");
    }

    private static String structuredId(Map<?, ?> answer, PendingIntentSelection state) {
        if (!answer.keySet().equals(Set.of("intentId", "confirmationId"))
                || !state.confirmationId().equals(answer.get("confirmationId"))
                || !(answer.get("intentId") instanceof String id) || id.isBlank()) {
            throw new IllegalArgumentException("selection format or confirmationId is invalid");
        }
        return id;
    }

    static Object resumeInput(AgentCallbackContext context, String callId) {
        Object raw = context.getExtra()
                .get(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.RESUME_USER_INPUT_KEY);
        if (raw instanceof InteractiveInput input) {
            return input.getUserInputs().getOrDefault(callId, input.getRawInputs());
        }
        if (raw instanceof Map<?, ?> map && map.containsKey(callId)) {
            return map.get(callId);
        }
        return raw;
    }

    private static void ask(AgentCallbackContext context, PendingIntentSelection state) {
        StringBuilder question = new StringBuilder("请选择要办理的业务：\n");
        for (int index = 0; index < state.candidates().size(); index++) {
            PendingIntentSelection.Candidate candidate = state.candidates().get(index);
            question.append(index + 1).append(". ").append(candidate.description()).append("\n");
        }
        question.append("请回复编号。");
        AskUserRequest request = new AskUserRequest();
        request.setMessage(question.toString());
        request.setQuestions(List.of(Map.of("question", question.toString(), "confirmationId", state.confirmationId(),
                "candidates", visibleCandidates(state))));
        request.putExtraField("confirmationId", state.confirmationId());
        throw new ToolInterruptException(request, ToolCall.class.cast(requireToolInputs(context).getToolCall()));
    }

    private static List<Map<String, String>> visibleCandidates(PendingIntentSelection state) {
        return state.candidates().stream().map(item -> Map.of("intentId", item.id(), "description", item.description()))
                .toList();
    }

    private static ToolCallInputs requireToolInputs(AgentCallbackContext context) {
        if (!(context.getInputs() instanceof ToolCallInputs inputs)) {
            throw new IllegalArgumentException("intent selection requires ToolCall inputs");
        }
        return inputs;
    }

    private static String requireCallId(ToolCallInputs inputs) {
        if ((ToolCall.class.cast(inputs.getToolCall())) == null
                || (ToolCall.class.cast(inputs.getToolCall())).getId() == null
                || (ToolCall.class.cast(inputs.getToolCall())).getId().isBlank()) {
            throw new IllegalArgumentException("intent selection requires a ToolCall ID");
        }
        return (ToolCall.class.cast(inputs.getToolCall())).getId();
    }

    static void fail(AgentCallbackContext context, String message) {
        clear(context);
        context.requestForceFinish(
                Map.of("output", message, "result_type", "answer", "ok", false, "code", "INTENT_SELECTION_FAILED"));
    }

    static void toolFinished(AgentCallbackContext context) {
        Optional<PendingIntentSelection> saved = pending(context);
        if (saved.isEmpty() || !(context.getInputs() instanceof ToolCallInputs inputs)
                || (ToolCall.class.cast(inputs.getToolCall())) == null) {
            return;
        }
        PendingIntentSelection state = saved.get();
        if (!state.executionToolCallId().equals((ToolCall.class.cast(inputs.getToolCall())).getId())) {
            return;
        }
        Optional<ToolInterruptException> interruption = interruption(context.getException());
        if (interruption.isPresent()) {
            ToolInterruptException interrupt = interruption.get();
            if (interrupt.getRequest() != null
                    && "a2a_delegate".equals(interrupt.getRequest().getExtraFields().get("_interrupt_kind"))) {
                save(context, state.handedOff());
            }
            return;
        }
        clear(context);
    }

    static Optional<ToolInterruptException> interruption(Throwable failure) {
        for (Throwable cursor = failure; cursor != null; cursor = cursor.getCause()) {
            if (cursor instanceof ToolInterruptException interrupt) {
                return Optional.of(interrupt);
            }
        }
        return Optional.empty();
    }
}

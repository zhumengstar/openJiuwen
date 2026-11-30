/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.questioner;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.context.ContextWindow;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.graph.pregel.GraphInterrupt;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.rails.RailsRegistry;
import com.openjiuwen.studio.dsl.util.TypeCoercer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Optional;
import java.util.concurrent.CompletionException;

/**
 * Questioner invoke engine — strict 1:1 with Python
 * {@code agent_runtime...questioner.Questioner} / {@code QuestionerDirectReplyHandler}.
 *
 * @since 2026-08-25
 */
public final class QuestionerEngine {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern TEMPLATE_VAR = Pattern.compile("\\{\\{\\s*([\\w.]+)\\s*\\}\\}");

    private final String nodeId;
    private final QuestionerConfig config;
    private final QuestionerLlmExtractor.ModelInvoker modelInvoker;

    /**
     * QuestionerEngine.
     *
     * @param nodeId nodeId
     * @param config config
     */
    public QuestionerEngine(String nodeId, QuestionerConfig config) {
        this(nodeId, config, null);
    }

    /**
     * QuestionerEngine with injectable LLM (tests).
     *
     * @param nodeId nodeId
     * @param config config
     * @param modelInvoker modelInvoker
     */
    public QuestionerEngine(String nodeId, QuestionerConfig config, QuestionerLlmExtractor.ModelInvoker modelInvoker) {
        this.nodeId = nodeId;
        this.config = config;
        this.modelInvoker = modelInvoker;
    }

    /**
     * invoke.
     *
     * @param inputs inputs
     * @param session session (nullable)
     * @return userFields map (already mapped names when finished); may still be interacting
     */
    public Map<String, Object> invoke(Map<String, Object> inputs, NodeSessionApi session) {
        return invoke(inputs, session, null);
    }

    /**
     * invoke with model context (Python {@code context} for chat history).
     *
     * @param inputs inputs
     * @param session session
     * @param context model context
     * @return userFields
     */
    public Map<String, Object> invoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        // L1#25 / oracle: only reply_directly runs the questioner path; other types (e.g. "reply")
        // leave invoke_result as {} — do not throw.
        if (!isReplyDirectly()) {
            return Map.of();
        }
        Map<String, Object> in = inputs == null ? Map.of() : inputs;
        Map<String, Object> userFields = userFieldsOf(in);
        mergeContextChatHistory(userFields, context);

        if (userFields.containsKey("answer")
                || userFields.containsKey("userAnswer")
                || userFields.containsKey("USER_RESPONSE")) {
            return finishFromExisting(userFields);
        }

        QuestionerState state = loadState(session, in);
        state.setInputs(in);
        boolean resuming = state.isUndergoingInteraction() || bool(in.get("__single_debug_recovery__"));
        syncTraceRedis(session, resuming);

        String query = queryOf(in, userFields);
        if (resuming) {
            String fromHistory = lastChatHistoryContent(userFields);
            if (!fromHistory.isBlank()) {
                query = fromHistory;
            }
        }
        traceUser(session, query);

        Map<String, Object> result;
        if (!resuming) {
            result = handleStart(userFields, in, session, context, state);
        } else {
            if (!state.isUndergoingInteraction()) {
                state.setStatus(QuestionerState.USER_INTERACT);
            }
            result = handleUserInteract(state, userFields, in, session, context);
        }

        QuestionerState current = stateFromResult(result, state);

        if (QuestionerState.USER_INTERACT.equals(current.status())) {
            storeState(session, current);
            // Python writes the custom stream first, then session.interact suspends.
            publishInterrupt(session, current.question());
            // A real session throws GraphInterrupt here. tryResumeInteract and buildInteractHang
            // run only when session is null, or when a test mock returns without throwing.
            collectViaInteract(session, current, true);
            QuestionerResumeResult resumeResult = tryResumeInteract(in, userFields, session, context, current)
                    .orElse(null);
            if (resumeResult != null) {
                return convertOutputNames(resumeResult.result());
            }
            return buildInteractHang(current, result);
        }

        storeState(session, new QuestionerState());
        deleteTraceRedis(session);
        return convertOutputNames(result);
    }

    private Optional<QuestionerResumeResult> tryResumeInteract(
            Map<String, Object> in, Map<String, Object> userFields, NodeSessionApi session,
            ModelContext context, QuestionerState current) {
        if (session == null) {
            return Optional.empty();
        }
        Object reply = tryLatestReply(session, current.question());
        if (reply == null) {
            return Optional.empty();
        }
        Map<String, Object> resumeIn = new LinkedHashMap<>(in);
        resumeIn.put("query", reply);
        resumeIn.put("__single_debug_recovery__", true);
        current.incrementResponseNum();
        Map<String, Object> result = handleUserInteract(current, userFields, resumeIn, session, context);
        QuestionerState afterResume = stateFromResult(result, current);
        if (!QuestionerState.USER_INTERACT.equals(afterResume.status())) {
            storeState(session, new QuestionerState());
            deleteTraceRedis(session);
            return Optional.of(new QuestionerResumeResult(result, afterResume));
        }
        return Optional.empty();
    }

    private Map<String, Object> buildInteractHang(QuestionerState current, Map<String, Object> result) {
        Map<String, Object> hang = new LinkedHashMap<>(result);
        hang.put("questionerState", "INPUT_REQUIRED");
        hang.put("hangState", "INPUT_REQUIRED");
        hang.put("STATUS", "INPUT_REQUIRED");
        // Python interact hang uses lowercase question; QUESTION is applied on finish convertOutputNames
        hang.put("question", current.question());
        hang.remove("QUESTION");
        return hang;
    }

    /**
     * Whether config is {@code reply_directly} (Python default) or unset/blank.
     *
     * @return true when the direct-reply path should run
     */
    private boolean isReplyDirectly() {
        Object raw =
                config.rawConfigs()
                        .getOrDefault("responseType", config.rawConfigs().get("response_type"));
        if (raw == null) {
            return true;
        }
        String type = String.valueOf(raw).trim();
        return type.isEmpty() || "reply_directly".equals(type);
    }

    private record QuestionerResumeResult(Map<String, Object> result, QuestionerState state) {}

    private Map<String, Object> handleStart(
            Map<String, Object> userFields,
            Map<String, Object> inputs,
            NodeSessionApi session,
            ModelContext context,
            QuestionerState unused) {
        String query = queryOf(inputs, userFields);
        QuestionerState state = new QuestionerState();
        rememberUser(state, context, query);

        if (config.hasQuestionContent()) {
            String question = formatTemplate(config.questionContent(), userFields);
            state.setStatus(QuestionerState.USER_INTERACT);
            state.setQuestion(question);
            rememberAssistant(state, context, question);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("question", question);
            out.put("_state", state.toMap());
            traceAssistant(session, question);
            return out;
        }
        if (config.needExtractFields()) {
            return runExtractCycle(
                    new ExtractCycleInputs(state, query, userFields), inputs, session, context);
        }
        throw new NodeExecutionException(
                nodeId,
                "jiuwen.questioner",
                NodeCauseCode.NODE_CONFIG_INVALID,
                "question_content is empty and no extractable fields are configured");
    }

    private Map<String, Object> handleUserInteract(
            QuestionerState state,
            Map<String, Object> userFields,
            Map<String, Object> inputs,
            NodeSessionApi session,
            ModelContext context) {
        String query = resolveInteractQuery(state, userFields, inputs, session);
        rememberUser(state, context, query);
        if (query != null && !query.isBlank()) {
            state.setUserResponse(query);
        }

        Map<String, Object> early = handleBreakOrConfirm(state, query);
        if (!early.isEmpty()) {
            return early;
        }

        if (config.hasQuestionContent() && !config.needExtractFields(state)) {
            state.setStatus(QuestionerState.END);
            String userResponse = resolveUserResponseFromHistory(userFields, query);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("user_response", userResponse);
            out.put("question", state.question());
            out.put("status", "end");
            out.put("_state", state.toMap());
            return out;
        }

        return runExtractCycle(
                new ExtractCycleInputs(state, query, userFields), inputs, session, context);
    }

    private String resolveInteractQuery(
            QuestionerState state,
            Map<String, Object> userFields,
            Map<String, Object> inputs,
            NodeSessionApi session) {
        String query = queryOf(inputs, userFields);
        if (bool(inputs.get("__single_debug_recovery__"))) {
            if (state.responseNum() == 0) {
                state.incrementResponseNum();
            }
        } else if (session != null) {
            Object reply = collectViaInteract(session, state, false);
            // Count a round when interact returns the reply, or when the reply is already
            // in the node query and interact has nothing pending. No reply and no query:
            // do not count. Python increments once after interact returns.
            if (reply != null) {
                query = String.valueOf(reply);
                state.incrementResponseNum();
            } else if (query != null && !query.isBlank()) {
                state.incrementResponseNum();
            } else {
                String.valueOf(Boolean.FALSE);
            }
        } else {
            String.valueOf(Boolean.FALSE);
        }
        return query;
    }

    private Map<String, Object> handleBreakOrConfirm(QuestionerState state, String query) {
        if (config.allowNodeBreak() && QuestionerKeywords.matchesBreak(query)) {
            state.setUserBreak(true);
            state.setStatus(QuestionerState.END);
            Map<String, Object> out = new LinkedHashMap<>(state.extractedFields());
            out.put("user_response", query);
            out.put("question", QuestionerKeywords.MSG_BREAK);
            out.put("status", "break");
            out.put("_state", state.toMap());
            return out;
        }
        if (config.allowNodeConfirm()
                && state.needUserConfirm()
                && QuestionerKeywords.matchesConfirm(query)) {
            state.setNeedUserConfirm(false);
            state.setStatus(QuestionerState.END);
            Map<String, Object> out = new LinkedHashMap<>(state.extractedFields());
            out.put("user_response", query);
            out.put("question", QuestionerKeywords.MSG_CONFIRMED);
            out.put("status", "confirmed");
            out.put("_state", state.toMap());
            return out;
        }
        return Map.of();
    }

    private record ExtractCycleInputs(QuestionerState state, String query, Map<String, Object> userFields) {}

    private Map<String, Object> runExtractCycle(
            ExtractCycleInputs inputs,
            Map<String, Object> rawInputs,
            NodeSessionApi session,
            ModelContext context) {
        QuestionerState state = inputs.state();
        String query = inputs.query();
        Map<String, Object> userFields = inputs.userFields();
        applyDialogueHistory(userFields, state);
        Map<String, Object> extracted = extractFields(query, userFields, state, session);
        // Python questioner.py:1323-1332 — rails apply to the CURRENT round's
        // extraction result only; state history never re-enters rails (a field
        // extracted earlier or filled by a default is not re-validated against
        // this round's user_input).
        Map<String, Object> current = new LinkedHashMap<>();
        extracted.forEach((k, v) -> {
            if (QuestionerState.truthyValue(v)) {
                current.put(k, v);
            }
        });
        RailsResult rails = applyRails(current, query, state, rawInputs);
        // Python questioner.py:1305-1359 — the rails result is the CURRENT round's
        // extraction view (failed fields are nulled there only); state is never
        // wholesale-replaced. Python _update_state_of_key_fields (1403-1406)
        // merges truthy values only, so historical valid values survive later
        // rounds' validation failures (#406 M16).
        for (Map.Entry<String, Object> e : rails.arguments().entrySet()) {
            if (QuestionerState.truthyValue(e.getValue())) {
                state.extractedFields().put(e.getKey(), e.getValue());
            }
        }
        // Python _update_param_default_value (questioner.py:1408-1416) runs AFTER
        // rails and feeds _update_state_of_key_fields (:993-994/:1003-1004):
        // truthy defaults fill fields still absent from state, so a field not
        // covered by any rails action is neither dropped nor re-asked (#406 fix r1).
        applyDefaults(state.extractedFields());
        state.fieldsCheckFailed().clear();
        state.fieldsCheckFailed().addAll(rails.failedFields());

        ContinueAskDecision decision = checkIfContinueAsk(state);
        Map<String, Object> out = new LinkedHashMap<>();
        if (decision.continueAsk()) {
            state.setStatus(QuestionerState.USER_INTERACT);
            state.setQuestion(decision.question());
            state.setNeedUserConfirm(decision.needUserConfirm());
            out.put("question", decision.question());
            rememberAssistant(state, context, decision.question());
            traceAssistant(session, decision.question());
        } else {
            state.setStatus(QuestionerState.END);
            out.put("status", "end");
            out.put("question", state.question());
            Map<String, Object> finalFields = finalKeyFields(state);
            out.putAll(finalFields);
            writeAssistantToContext(context, jsonFields(finalFields));
        }
        if (query != null && !query.isBlank()) {
            out.put("user_response", query);
        }
        out.put("_state", state.toMap());
        return out;
    }

    private ContinueAskDecision checkIfContinueAsk(QuestionerState state) {
        List<QuestionerField> missing = nonExtracted(state);
        if (!missing.isEmpty()) {
            if (state.responseNum() >= config.maxResponse()) {
                // Python questioner.py:1445-1455 — reaching max_response ends WITHOUT
                // clearing fields_check_failed (the log message says "clearing" but
                // the code does not clear); failed fields still emit "" at the end.
                return ContinueAskDecision.end();
            }
            String q = QuestionerRailsHints.constructContinueQuestion(config, missing);
            state.setNeedUserConfirm(false);
            return ContinueAskDecision.ask(q, false);
        }
        if (config.allowNodeConfirm()) {
            String q = QuestionerRailsHints.constructConfirmationQuestion(config, state.extractedFields());
            state.setNeedUserConfirm(true);
            return ContinueAskDecision.ask(q, true);
        }
        return ContinueAskDecision.end();
    }

    private static Map<String, Object> finalKeyFields(QuestionerState state) {
        // Python questioner.py:1474-1482 — end output iterates state's extracted
        // fields; failed fields emit "" (key present), never-extracted keys are absent.
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : state.extractedFields().entrySet()) {
            if (state.fieldsCheckFailed().contains(e.getKey())) {
                out.put(e.getKey(), "");
            } else {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    private static String jsonFields(Map<String, Object> fields) {
        try {
            return MAPPER.writeValueAsString(fields);
        } catch (JsonProcessingException e) {
            return String.valueOf(fields);
        }
    }

    private List<QuestionerField> nonExtracted(QuestionerState state) {
        List<QuestionerField> missing = new ArrayList<>();
        for (QuestionerField f : config.keyFields()) {
            if (!f.required()) {
                continue;
            }
            Object v = state.extractedFields().get(f.fieldName());
            if (!QuestionerState.truthyValue(v)) {
                missing.add(f);
            } else if (state.fieldsCheckFailed().contains(f.fieldName())) {
                missing.add(f);
            } else {
                String.valueOf(Boolean.FALSE);
            }
        }
        return missing;
    }

    private Map<String, Object> extractFields(
            String query, Map<String, Object> userFields, QuestionerState state, NodeSessionApi session) {
        if (config.rawConfigs().containsKey("mockExtractedFields")) {
            return new LinkedHashMap<>(config.mockExtractedFields());
        }
        if (config.hasModelWiring() || modelInvoker != null) {
            QuestionerLlmExtractor extractor =
                    new QuestionerLlmExtractor(nodeId, config, modelInvoker);
            List<Map<String, String>> history = chatHistoryFrom(userFields, query);
            return extractor.extract(query, history, state, session);
        }
        throw new NodeExecutionException(
                nodeId,
                "jiuwen.questioner",
                NodeCauseCode.NODE_INVOKE_FAILED,
                "failed to invoke llm for extraction: model wiring is required");
    }

    private static List<Map<String, String>> chatHistoryFrom(Map<String, Object> userFields, String query) {
        List<Map<String, String>> history = new ArrayList<>();
        Object raw = userFields.get("chatHistory");
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, String> turn = new LinkedHashMap<>();
                    Object role = m.get("role");
                    Object content = m.get("content");
                    turn.put("role", role == null ? "user" : String.valueOf(role));
                    turn.put("content", content == null ? "" : String.valueOf(content));
                    history.add(turn);
                }
            }
        }
        if (history.isEmpty()
                || "assistant".equalsIgnoreCase(history.get(history.size() - 1).get("role"))) {
            if (query != null && !query.isBlank()) {
                Map<String, String> turn = new LinkedHashMap<>();
                turn.put("role", "user");
                turn.put("content", query);
                history.add(turn);
            }
        }
        return history;
    }

    private void mergeContextChatHistory(Map<String, Object> userFields, ModelContext context) {
        if (!config.withChatHistory() || context == null) {
        return;
    }
        if (userFields.containsKey("chatHistory")) {
            return;
        }
        try {
            Integer dialogueRound = chatHistoryMaxRounds();
            ContextWindow window;
            try {
                java.util.concurrent.CompletionStage<ContextWindow> windowStage =
                        context.getContextWindow(null, null, null, dialogueRound, null);
                window = windowStage != null ? windowStage.toCompletableFuture().join() : null;
            } catch (BaseError | CompletionException e) {
                // getContextWindow 参数校验抛 BaseError；join() 异步失败包装为 CompletionException
                window = null;
            }
            List<BaseMessage> messages =
                    window != null && window.getMessages() != null
                            ? window.getMessages()
                            : context.getMessages();
            if (messages == null || messages.isEmpty()) {
                return;
            }
            List<Map<String, String>> history = new ArrayList<>();
            for (BaseMessage msg : messages) {
                if (msg == null) {
                    continue;
                }
                Map<String, String> turn = new LinkedHashMap<>();
                String role = msg.getRole();
                if (role == null || role.isBlank()) {
                    String simple = msg.getClass().getSimpleName().toLowerCase();
                    if (simple.contains("system")) {
                        role = "system";
                    } else if (simple.contains("assistant")) {
                        role = "assistant";
                    } else {
                        role = "user";
                    }
                }
                turn.put("role", role);
                turn.put("content", msg.getContent() == null ? "" : String.valueOf(msg.getContent()));
                history.add(turn);
            }
            if (!history.isEmpty()) {
                userFields.put("chatHistory", history);
            }
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // soft-fail
        }
    }

    private void rememberUser(QuestionerState state, ModelContext context, String content) {
        writeUserToContext(context, content);
        if (config.withChatHistory()) {
            state.appendDialogue("user", content);
        }
    }

    private void rememberAssistant(QuestionerState state, ModelContext context, String content) {
        writeAssistantToContext(context, content);
        if (config.withChatHistory()) {
            state.appendDialogue("assistant", content);
        }
    }

    /**
     * Python {@code _get_latest_chat_history}: prefer the context window when it
     * already covers the remembered turns; otherwise use the dialogue persisted
     * on questioner state (the resumed {@link ModelContext} is often empty).
     *
     * @param userFields userFields
     * @param state state
     */
    private void applyDialogueHistory(Map<String, Object> userFields, QuestionerState state) {
        if (!config.withChatHistory() || state.dialogue().isEmpty()) {
            return;
        }
        Object raw = userFields.get("chatHistory");
        if (raw instanceof List<?> list && list.size() >= state.dialogue().size()) {
            return;
        }
        userFields.put("chatHistory", new ArrayList<>(state.dialogue()));
    }

    private void writeUserToContext(ModelContext context, String content) {
        if (!config.withChatHistory() || context == null || content == null || content.isEmpty()) {
        return;
    }
        try {
            context.addMessages(new UserMessage(content));
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // soft-fail
        }
    }

    private void writeAssistantToContext(ModelContext context, String content) {
        if (!config.withChatHistory() || context == null || content == null || content.isEmpty()) {
        return;
    }
        try {
            context.addMessages(new AssistantMessage(content));
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // soft-fail
        }
    }

    private Integer chatHistoryMaxRounds() {
        Object raw =
                config.rawConfigs()
                        .getOrDefault(
                                "chatHistoryMaxRounds",
                                config.rawConfigs().get("chat_history_max_rounds"));
        int n = 5;
        if (raw instanceof Number num) {
            n = num.intValue();
        } else if (raw != null && !String.valueOf(raw).isBlank()) {
            try {
                n = Integer.parseInt(String.valueOf(raw).trim());
            } catch (NumberFormatException ignored) {
                n = 5;
            }
        } else {
            String.valueOf(Boolean.FALSE);
        }
        return n > 0 ? n : 0;
    }

    private void syncTraceRedis(NodeSessionApi session, boolean resuming) {
        String sessionId = sessionIdOf(session);
        if (sessionId == null) {
            return;
        }
        if (resuming) {
            QuestionerTraceStore.recoverToSession(sessionId, nodeId, session);
        } else {
            QuestionerTraceStore.delete(sessionId, nodeId);
        }
    }

    private void deleteTraceRedis(NodeSessionApi session) {
        String sessionId = sessionIdOf(session);
        if (sessionId != null) {
            QuestionerTraceStore.delete(sessionId, nodeId);
        }
    }

    private void traceUser(NodeSessionApi session, String user) {
        Map<String, Object> userTrace = Map.of("user", user == null ? "" : user);
        softTrace(session, userTrace);
        appendRedisTrace(session, userTrace);
    }

    private void traceAssistant(NodeSessionApi session, String assistant) {
        Map<String, Object> asstTrace = Map.of("assistant", assistant == null ? "" : assistant);
        softTrace(session, asstTrace);
        appendRedisTrace(session, asstTrace);
    }

    private void softTrace(NodeSessionApi session, Map<String, Object> data) {
        if (session == null) {
        return;
    }
        try {
            session.trace(data);
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock
        }
    }

    private void appendRedisTrace(NodeSessionApi session, Map<String, Object> data) {
        String sessionId = sessionIdOf(session);
        if (sessionId == null) {
            return;
        }
        QuestionerTraceStore.append(sessionId, nodeId, data);
    }

    private static String sessionIdOf(NodeSessionApi session) {
        if (session == null) {
        return "";
    }
        try {
            String id = session.getSessionId();
            return id == null || id.isBlank() ? "" : id;
        } catch (NullPointerException | ClassCastException
            | IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException e) {
            return "";
        }
    }

    private Map<String, Object> filterKnown(Map<String, Object> parsed) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (QuestionerField f : config.keyFields()) {
            if (parsed.containsKey(f.fieldName())) {
                out.put(f.fieldName(), convertType(parsed.get(f.fieldName()), f.type()));
            }
        }
        return out;
    }

    private void applyDefaults(Map<String, Object> fields) {
        // Python _update_param_default_value (questioner.py:1408-1416) — truthy
        // defaults fill only slots that hold no truthy value yet; runs after
        // rails directly against state, grow-only like the state merge (#406 fix r1).
        for (QuestionerField f : config.keyFields()) {
            if (!QuestionerState.truthyValue(fields.get(f.fieldName()))
                    && QuestionerState.truthyValue(f.defaultValue())) {
                fields.put(f.fieldName(), f.defaultValue());
            }
        }
    }

    private RailsResult applyRails(
            Map<String, Object> fields, String userInput, QuestionerState state, Map<String, Object> inputs) {
        Map<String, Object> before = new LinkedHashMap<>(fields);
        if (config.railsConfig() == null || config.railsConfig().isEmpty()) {
            return new RailsResult(before, List.of());
        }
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("arguments", before);
        ctx.put("inputs", state.inputs().isEmpty() ? inputs : state.inputs());
        ctx.put("outputs", QuestionerRailsHints.fieldOutputsForRails(config));
        ctx.put("extracted_args", new LinkedHashMap<>(state.extractedFields()));
        ctx.put("user_input", userInput == null ? "" : userInput);
        Map<String, Object> after = RailsRegistry.executeRails(config.railsConfig(), ctx);
        List<String> failed = new ArrayList<>();
        // Python questioner.py:1340-1357 — failed = non-null keys before rails that
        // are null-or-absent after rails. Actions return only their extra_args keys
        // (base.py:82-95), so uncovered fields disappear and count as failed (#406 M17).
        for (Map.Entry<String, Object> e : before.entrySet()) {
            if (e.getValue() == null) {
                continue;
            }
            if (after.get(e.getKey()) == null) {
                failed.add(e.getKey());
                after.put(e.getKey(), null);
            }
        }
        for (QuestionerField f : config.keyFields()) {
            if (after.containsKey(f.fieldName()) && after.get(f.fieldName()) != null) {
                after.put(f.fieldName(), convertType(after.get(f.fieldName()), f.type()));
            }
        }
        return new RailsResult(after, failed);
    }

    private static Object convertType(Object value, String type) {
        return TypeCoercer.coerce(value, type, null, false);
    }
    private QuestionerState stateFromResult(Map<String, Object> result, QuestionerState fallback) {
        Object raw = result.get("_state");
        if (raw instanceof Map<?, ?> m) {
            Map<String, Object> cast = new LinkedHashMap<>();
            m.forEach((k, v) -> cast.put(String.valueOf(k), v));
            return QuestionerState.fromMap(cast);
        }
        return fallback;
    }

    private Map<String, Object> convertOutputNames(Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            if ("_state".equals(e.getKey())) {
                continue;
            }
            String key =
                    switch (e.getKey()) {
                        case "user_response" -> "USER_RESPONSE";
                        case "question" -> "QUESTION";
                        case "status" -> "STATUS";
                        default -> e.getKey();
                    };
            out.put(key, e.getValue());
        }
        out.put("questionerState", "answered");
        out.put("hangState", "Continue");
        return out;
    }

    private Map<String, Object> finishFromExisting(Map<String, Object> uf) {
        Map<String, Object> out = new LinkedHashMap<>(uf);
        out.putIfAbsent("questionerState", "answered");
        out.putIfAbsent("hangState", "Continue");
        if (uf.containsKey("answer") && !uf.containsKey("USER_RESPONSE")) {
            out.put("USER_RESPONSE", uf.get("answer"));
        }
        if (uf.containsKey("userAnswer") && !uf.containsKey("USER_RESPONSE")) {
            out.put("USER_RESPONSE", uf.get("userAnswer"));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private QuestionerState loadState(NodeSessionApi session, Map<String, Object> inputs) {
        Object fromInput = inputs.get(QuestionerState.KEY);
        if (fromInput instanceof Map<?, ?> m) {
            Map<String, Object> cast = new LinkedHashMap<>();
            m.forEach((k, v) -> cast.put(String.valueOf(k), v));
            return QuestionerState.fromMap(cast);
        }
        if (session != null) {
            try {
                Object s = session.getState(QuestionerState.KEY);
                if (s instanceof Map<?, ?> m) {
                    Map<String, Object> cast = new LinkedHashMap<>();
                    m.forEach((k, v) -> cast.put(String.valueOf(k), v));
                    return QuestionerState.fromMap(cast);
                }
                        } catch (IllegalStateException | ClassCastException
                    | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
                // mock
            }
        }
        return new QuestionerState();
    }

    private void storeState(NodeSessionApi session, QuestionerState state) {
        if (session == null) {
        return;
    }
        try {
            session.updateState(Map.of(QuestionerState.KEY, state.toMap()));
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock
        }
    }

    private void publishInterrupt(NodeSessionApi session, String question) {
        if (session == null) {
        return;
    }
        try {
            Map<String, Object> custom = new LinkedHashMap<>();
            custom.put("answer", question);
            custom.put("result", question);
            custom.put("node_id", nodeId);
            custom.put("node_name", nodeDisplayName());
            custom.put("node_type", "jiuwen.questioner");
            custom.put("should_interrupt", true);
            session.writeCustomStream(Map.of("type", "partial_content", "index", 0, "data", custom));
            session.writeCustomStream(Map.of("type", "message_end", "index", 1, "data", custom));
            session.updateState(Map.of(
                    "hangState",
                    "INPUT_REQUIRED",
                    "questionerState",
                    "INPUT_REQUIRED",
                    "feat008",
                    "INPUT_REQUIRED",
                    "question",
                    question,
                    "nodeId",
                    nodeId));
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock / no stream
        }
    }

    private String nodeDisplayName() {
        Object name = config.rawConfigs().get("name");
        if (name != null && !String.valueOf(name).isBlank()) {
            return String.valueOf(name);
        }
        return nodeId;
    }

    private static String lastChatHistoryContent(Map<String, Object> userFields) {
        Object raw = userFields.get("chatHistory");
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return "";
        }
        for (int i = list.size() - 1; i >= 0; i--) {
            Object item = list.get(i);
            if (item instanceof Map<?, ?> m) {
                Object content = m.get("content");
                if (content != null && !String.valueOf(content).isEmpty()) {
                    return String.valueOf(content);
                }
            }
        }
        return "";
    }

    /**
     * Python {@code chat_history[-1].content} with {@code query} fallback.
     *
     * @param userFields userFields
     * @param query query
     * @return result
     * @since 0.1.0
     */
    private static String resolveUserResponseFromHistory(Map<String, Object> userFields, String query) {
        String fromHistory = lastChatHistoryContent(userFields);
        if (!fromHistory.isBlank()) {
            return fromHistory;
        }
        return query == null ? "" : query;
    }

    private Object collectViaInteract(NodeSessionApi session, QuestionerState state, boolean suspend) {
        return collectViaInteractOpt(session, state, suspend).orElse(null);
    }

    private Optional<Object> collectViaInteractOpt(NodeSessionApi session, QuestionerState state, boolean suspend) {
        if (session == null) {
        return Optional.empty();
    }
        try {
            // Python await session.interact(question) passes the question string. Core
            // WorkflowController treats a Map last_interaction_value as structured data and
            // will not re-enter the node. This module's controller frame reader accepts both.
            return Optional.ofNullable(session.interact(state.question()));
        } catch (Exception e) {
            // GraphInterrupt（core 0.1.17 起经 sneaky-throw 传播：interact 无待恢复输入
            // 而挂起）无法按声明 catch，并入 Exception 分流 —— 与 0.1.16 的错误集合同样
            // 落空返回；其余异常保持 0.1.16 上抛语义
            if (e instanceof GraphInterrupt) {
                if (suspend) {
                    // Still asking: stop the graph. Resume collection passes suspend=false
                    // so an already-delivered reply in node inputs can be extracted.
                    throw throwUnchecked(e);
                }
                return Optional.empty();
            }
            if (e instanceof IllegalStateException || e instanceof ClassCastException
                    || e instanceof NullPointerException || e instanceof IllegalArgumentException
                    || e instanceof IndexOutOfBoundsException) {
                return Optional.empty();
            }
            throw throwUnchecked(e);
        }
    }

    private Object tryLatestReply(NodeSessionApi session, String question) {
        return tryLatestReplyOpt(session, question).orElse(null);
    }

    private Optional<Object> tryLatestReplyOpt(NodeSessionApi session, String question) {
        try {
            return Optional.ofNullable(session.userLatestInput(question));
        } catch (Exception e) {
            // GraphInterrupt（core 0.1.17 起经 sneaky-throw 传播：interact 无待恢复输入
            // 而挂起）无法按声明 catch，并入 Exception 分流 —— 与 0.1.16 的错误集合同样
            // 落空返回；其余异常保持 0.1.16 上抛语义
            if (e instanceof GraphInterrupt
                    || e instanceof IllegalStateException || e instanceof ClassCastException
                    || e instanceof NullPointerException || e instanceof IllegalArgumentException
                    || e instanceof IndexOutOfBoundsException) {
                return Optional.empty();
            }
            throw throwUnchecked(e);
        }
    }

    static String formatTemplate(String template, Map<String, Object> userFields) {
        Matcher m = TEMPLATE_VAR.matcher(template);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String path = m.group(1);
            Object val = resolvePath(userFields, path);
            m.appendReplacement(sb, Matcher.quoteReplacement(val == null ? "" : String.valueOf(val)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static Object resolvePath(Map<String, Object> uf, String path) {
        return resolvePathOpt(uf, path).orElse(null);
    }

    private static Optional<Object> resolvePathOpt(Map<String, Object> uf, String path) {
        if (uf.containsKey(path)) {
        return Optional.ofNullable(uf.get(path));
    }
        if (path.startsWith("userFields.")) {
            return Optional.ofNullable(uf.get(path.substring("userFields.".length())));
        }
        String[] parts = path.split("\\.");
        Object cur = uf;
        for (String p : parts) {
            if (!(cur instanceof Map<?, ?> map)) {
                return Optional.empty();
            }
            cur = map.get(p);
        }
        return Optional.ofNullable(cur);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> userFieldsOf(Map<String, Object> inputs) {
        Object uf = inputs.get("userFields");
        if (uf instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return new LinkedHashMap<>(inputs);
    }

    private static String queryOf(Map<String, Object> inputs, Map<String, Object> userFields) {
        Object q = inputs.get("query");
        if (q != null) {
            return String.valueOf(q);
        }
        Object uq = userFields.get("query");
        return uq == null ? "" : String.valueOf(uq);
    }

    private static boolean bool(Object o) {
        return o instanceof Boolean b ? b : o != null && Boolean.parseBoolean(String.valueOf(o));
    }
    private record RailsResult(Map<String, Object> arguments, List<String> failedFields) {}

    private record ContinueAskDecision(boolean continueAsk, String question, boolean needUserConfirm) {
        static ContinueAskDecision end() {
        return new ContinueAskDecision(false, "", false);
    }
        static ContinueAskDecision ask(String question, boolean needUserConfirm) {
            return new ContinueAskDecision(true, question, needUserConfirm);
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException throwUnchecked(Throwable throwable) throws E {
        throw (E) throwable;
    }
}

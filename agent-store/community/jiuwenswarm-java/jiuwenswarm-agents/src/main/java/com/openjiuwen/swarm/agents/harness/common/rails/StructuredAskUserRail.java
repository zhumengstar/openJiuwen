/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptionState;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.rails.interrupt.AskUserRail;
import com.openjiuwen.harness.rails.interrupt.ApproveResult;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;
import com.openjiuwen.harness.rails.interrupt.InterruptResult;
import com.openjiuwen.harness.rails.interrupt.RejectResult;

import com.openjiuwen.swarm.agents.harness.common.prompt.PromptBuilder;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Extended AskUserRail that supports structured questions with options.
 *
 * <p>Translates {@code rails/ask_user_rail.py::StructuredAskUserRail}.
 *
 * <p>The upstream AskUserRail (from openjiuwen) only accepts a plain {@code query} string.
 * This subclass extends the {@code ask_user} tool schema with an optional {@code questions}
 * parameter, allowing the LLM to present multi-choice options to the user.
 *
 * <p>When {@code questions} is provided, the interrupt payload includes structured
 * question data that the frontend TUI renders as clickable options instead
 * of a free-text input box.
 *
 * <p>The key mechanism: {@code ToolCallInterruptRequest.tool_args} preserves the original
 * tool call arguments (including {@code questions}). The interrupt_helpers pipeline
 * extracts questions from tool_args so the frontend can render them.
 *
 * <p>The Python class extends {@code AskUserRail} (which extends {@code BaseInterruptRail});
 * the Java port extends {@link DeepAgentRail} directly and inlines the interrupt-rail
 * helpers (reject/interrupt/applyDecision) following the project convention.
 *
 * @since 0.2.5
 */
public class StructuredAskUserRail extends DeepAgentRail {

    private static final Logger LOG = LoggerFactory.getLogger(StructuredAskUserRail.class);

    /** Maximum number of structured questions allowed per ask_user call. */
    public static final int MAX_STRUCTURED_QUESTIONS = 4;

    /** Sentinel key used to carry free-text answers through the structured path. */
    private static final String FREE_TEXT_KEY = "__free_text__";

    private final Set<String> toolNames = new LinkedHashSet<>();
    private final List<StructuredAskUserTool> structuredTools = new ArrayList<>();
    private final String language;

    /**
     * Create a structured ask-user rail with default tool-name interception.
     *
     * @param language target prompt language ("cn" or "en"); null resolves via env/default
     */
    public StructuredAskUserRail(String language) {
        this(null, language);
    }

    /**
     * Create a structured ask-user rail.
     *
     * @param toolNames tool names to intercept; null defaults to ["ask_user"]
     * @param language target prompt language; null resolves via env/default
     */
    public StructuredAskUserRail(Iterable<String> toolNames, String language) {
        if (toolNames == null) {
            this.toolNames.add("ask_user");
        } else {
            for (String name : toolNames) {
                if (name != null && !name.isEmpty()) {
                    this.toolNames.add(name);
                }
            }
        }
        this.language = language;
        setPriority(90);
    }

    /**
     * Return the list of registered structured tools.
     *
     * @return unmodifiable snapshot of structured tools
     */
    public List<StructuredAskUserTool> getStructuredTools() {
        return Collections.unmodifiableList(structuredTools);
    }

    // ── lifecycle hooks ─────────────────────────────────────────────

    @Override
    public int priority() {
        return 90;
    }

    @Override
    public void init(Object agent) {
        String resolvedLanguage = language != null ? language : PromptBuilder.resolveLanguage();
        String agentId = resolveAgentId(agent);
        StructuredAskUserTool tool = new StructuredAskUserTool(resolvedLanguage, agentId);
        structuredTools.clear();
        structuredTools.add(tool);

        // Unified registration: add_ability qualifies the stateful tool id to
        // "{name}_{owner_id}" and binds it in the resource manager, so
        // teardown_tools drops it at round-end instead of leaking a bare id that
        // refresh-warns on the next native rebuild.
        registerAbility(agent, tool.getCard(), tool);
    }

    @Override
    public void uninit(Object agent) {
        Object abilityManager = resolveAttribute(agent, "abilityManager");
        if (abilityManager == null) {
            abilityManager = resolveAttribute(agent, "ability_manager");
        }
        if (abilityManager == null) {
            structuredTools.clear();
            return;
        }
        for (StructuredAskUserTool tool : structuredTools) {
            String name = null;
            ToolCard card = tool.getCard();
            if (card != null) {
                name = card.getName();
            }
            if (name != null && !name.isEmpty()) {
                removeAbility(abilityManager, name);
            }
        }
        structuredTools.clear();
    }

    /**
     * Intercept the ask_user tool call and resolve structured answers.
     *
     * <p>Mirrors Python {@code BaseInterruptRail.before_tool_call} + {@code resolve_interrupt}.
     */
    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        String toolName = inputs.getToolName();
        if (toolName == null || !toolNames.contains(toolName)) {
            return;
        }

        ToolCall toolCall = (ToolCall) inputs.getToolCall();
        String toolCallId = toolCall != null ? toolCall.getId() : "";
        Object userInput = getUserInput(ctx, toolCallId);

        InterruptDecision decision = resolveInterrupt(ctx, toolCall, userInput);
        applyDecision(ctx, toolCall, decision);
    }

    // ── interrupt resolution ─────────────────────────────────────────

    /**
     * Handle interrupt resolution with structured answer support.
     *
     * <p>For structured questions: {@code userInput} contains a dict with an {@code answers}
     * key mapping question text to selected option label. We convert this to
     * a rejection with the answer text.
     *
     * <p>For plain query: delegate to parent-class behavior ({@link AskUserRail.AskUserPayload}).
     *
     * @param ctx       callback context
     * @param toolCall  the tool call being intercepted; may be null
     * @param userInput user input from resume (null if first time)
     * @return interrupt decision
     */
    private InterruptDecision resolveInterrupt(AgentCallbackContext ctx, ToolCall toolCall, Object userInput) {
        Map<String, Object> args = parseToolArgs(toolCall);
        Object rawQuestions = args.get("questions");
        if (args.containsKey("questions") && !(rawQuestions instanceof List<?>)) {
            return reject("[INVALID_ARGUMENT] questions must be an array when provided.");
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> questionsData = rawQuestions instanceof List<?> list
                ? castToListOfMaps(list)
                : null;

        if (questionsData != null && questionsData.size() > MAX_STRUCTURED_QUESTIONS) {
            return reject(
                    "[INVALID_ARGUMENT] ask_user accepts at most "
                            + MAX_STRUCTURED_QUESTIONS + " questions per call; "
                            + "received " + questionsData.size() + ". "
                            + "Split them across multiple calls.");
        }

        if (questionsData != null) {
            for (int questionIndex = 0; questionIndex < questionsData.size(); questionIndex++) {
                Map<String, Object> question = questionsData.get(questionIndex);
                RejectResult invalid = validateQuestion(question, questionIndex);
                if (invalid != null) {
                    return invalid;
                }
            }
        }

        if (userInput == null) {
            return interrupt(buildAskRequest(toolCall));
        }

        // Detect if this was a structured questions call by checking tool_args
        boolean isStructured = questionsData != null && !questionsData.isEmpty();

        if (isStructured) {
            try {
                StructuredAskUserPayload payload = toStructuredPayload(userInput, toolCall);
                if (payload == null) {
                    return interrupt(buildAskRequest(toolCall));
                }

                // Format answer as readable text for the LLM
                List<String> answerParts = new ArrayList<>();
                for (Map.Entry<String, Object> entry : payload.getAnswers().entrySet()) {
                    String qText = entry.getKey();
                    Object selected = entry.getValue();
                    String valueText = toValueText(selected);
                    if (FREE_TEXT_KEY.equals(qText)) {
                        answerParts.add(valueText);
                    } else {
                        answerParts.add(qText + ": " + valueText);
                    }
                }
                String answerText = answerParts.isEmpty() ? "" : String.join("\n", answerParts);
                if (answerText.trim().isEmpty()) {
                    // Empty resume (e.g. bare Other) must not look like a valid answer (#2330).
                    return reject("[INVALID_ARGUMENT] answers must include at least "
                            + "one non-empty response.");
                }
                LOG.info("[StructuredAskUserRail] Resolved structured answer: {}", answerText);
                return reject(answerText);
            } catch (RuntimeException exc) {
                LOG.warn("[StructuredAskUserRail] Failed to parse structured answer: {}, "
                        + "falling back to interrupt", exc.getMessage());
                return interrupt(buildAskRequest(toolCall));
            }
        }

        // Plain query — delegate to AskUserRail.AskUserPayload-based behavior.
        if (userInput instanceof AskUserRail.AskUserPayload) {
            return resolvePlainAskUserPayload(toolCall, (AskUserRail.AskUserPayload) userInput);
        }
        if (userInput instanceof String text) {
            return reject(text);
        }
        if (userInput instanceof Map<?, ?> map) {
            AskUserRail.AskUserPayload payload = parseUserInputDict(castStringObjectMap(map), toolCall);
            if (payload == null || payload.answers() == null || payload.answers().isEmpty()) {
                return interrupt(buildAskRequest(toolCall));
            }
            return reject(formatToolResult(toolCall, payload));
        }
        return interrupt(buildAskRequest(toolCall));
    }

    /**
     * Validate a single structured question entry.
     *
     * @param question      question map
     * @param questionIndex index in the questions array
     * @return rejection decision when invalid, null when valid
     */
    private RejectResult validateQuestion(Map<String, Object> question, int questionIndex) {
        if (!(question instanceof Map<?, ?>)) {
            return reject("[INVALID_ARGUMENT] questions[" + questionIndex + "] "
                    + "must be an object.");
        }
        Object questionTextObj = question.get("question");
        if (!(questionTextObj instanceof String questionText) || questionText.strip().isEmpty()) {
            return reject("[INVALID_ARGUMENT] questions[" + questionIndex + "].question "
                    + "is required and must be a non-empty string.");
        }
        if (question.containsKey("header")) {
            Object header = question.get("header");
            if (!(header instanceof String)) {
                return reject("[INVALID_ARGUMENT] questions[" + questionIndex + "].header "
                        + "must be a string when provided.");
            }
        }
        if (!question.containsKey("options")) {
            return null;
        }
        Object optionsObj = question.get("options");
        if (!(optionsObj instanceof List<?> options)) {
            return reject("[INVALID_ARGUMENT] questions[" + questionIndex + "].options "
                    + "must be an array when provided.");
        }
        for (int optionIndex = 0; optionIndex < options.size(); optionIndex++) {
            Object option = options.get(optionIndex);
            String label = null;
            if (option instanceof Map<?, ?> optMap) {
                Object labelObj = optMap instanceof Map<?, ?> m ? m.get("label") : null;
                if (labelObj instanceof String s) {
                    label = s;
                }
            }
            if (label == null || label.strip().isEmpty()) {
                String path = "questions[" + questionIndex + "]."
                        + "options[" + optionIndex + "].label";
                return reject("[INVALID_ARGUMENT] " + path + " is required "
                        + "and must be a non-empty string.");
            }
        }
        if (!options.isEmpty() && !(options.size() >= 2 && options.size() <= 4)) {
            return reject("[INVALID_ARGUMENT] questions[" + questionIndex + "].options "
                    + "must contain either 0 or 2-4 items; "
                    + "received " + options.size() + ".");
        }
        return null;
    }

    /**
     * Convert a raw user-input object into a {@link StructuredAskUserPayload}.
     *
     * @param userInput raw resume payload
     * @param toolCall  originating tool call (for fallback parsing)
     * @return structured payload, or null to fall back to an interrupt
     */
    private StructuredAskUserPayload toStructuredPayload(Object userInput, ToolCall toolCall) {
        if (userInput instanceof StructuredAskUserPayload payload) {
            return payload;
        }
        if (userInput instanceof Map<?, ?> map) {
            Map<String, Object> dict = castStringObjectMap(map);
            if (dict.containsKey("answers")) {
                Object answersObj = dict.get("answers");
                return StructuredAskUserPayload.fromAnswers(toAnswersMap(answersObj));
            }
            // Frontend sends answers as {question: selected_option}
            return StructuredAskUserPayload.fromAnswers(toAnswersMap(dict));
        }
        if (userInput instanceof AskUserRail.AskUserPayload askUserPayload) {
            // Upstream AskUserRail.AskUserPayload changed: answer (str) -> answers (dict)
            Object freeText = resolveAttribute(askUserPayload, "answer");
            if (freeText != null) {
                Map<String, Object> answers = new LinkedHashMap<>();
                answers.put(FREE_TEXT_KEY, freeText);
                return StructuredAskUserPayload.fromAnswers(answers);
            }
            Map<String, Object> answers = new LinkedHashMap<>();
            if (askUserPayload.answers() != null) {
                answers.putAll(askUserPayload.answers());
            }
            return StructuredAskUserPayload.fromAnswers(answers);
        }
        if (userInput instanceof String text) {
            Map<String, Object> answers = new LinkedHashMap<>();
            answers.put(FREE_TEXT_KEY, text);
            return StructuredAskUserPayload.fromAnswers(answers);
        }
        return null;
    }

    /**
     * Resolve the plain (non-structured) ask_user payload path, mirroring upstream
     * {@code AskUserRail.resolve_interrupt}.
     */
    private InterruptDecision resolvePlainAskUserPayload(ToolCall toolCall, AskUserRail.AskUserPayload payload) {
        if (payload.answers() == null || payload.answers().isEmpty()) {
            return interrupt(buildAskRequest(toolCall));
        }
        return reject(formatToolResult(toolCall, payload));
    }

    // ── decision helpers (inline BaseInterruptRail API) ────────────

    /**
     * Create a rejection decision.
     *
     * @param toolResult synthetic tool result text
     * @return reject decision
     */
    private RejectResult reject(Object toolResult) {
        return new RejectResult(toolResult, null);
    }

    /**
     * Create an interrupt decision.
     *
     * @param request interrupt request
     * @return interrupt decision
     */
    private InterruptResult interrupt(InterruptRequest request) {
        return new InterruptResult(request);
    }

    /**
     * Apply an interrupt decision to the callback context (approve/reject/interrupt).
     *
     * @param ctx      callback context
     * @param toolCall current tool call
     * @param decision decision returned by {@link #resolveInterrupt}
     */
    private void applyDecision(AgentCallbackContext ctx, ToolCall toolCall, InterruptDecision decision) {
        ToolCallInputs inputs = null;
        if (ctx.getInputs() instanceof ToolCallInputs) {
            inputs = (ToolCallInputs) ctx.getInputs();
        }
        if (inputs == null) {
            return;
        }
        if (decision instanceof ApproveResult approveResult) {
            if (approveResult.newArgs() != null) {
                inputs.setToolArgs(approveResult.newArgs());
            }
            return;
        }
        if (decision instanceof RejectResult rejectResult) {
            ctx.getExtra().put("_skip_tool", Boolean.TRUE);
            inputs.setToolResult(rejectResult.toolResult());
            ToolMessage toolMessage = rejectResult.toolMessage();
            if (toolMessage == null) {
                String toolCallId = toolCall != null ? toolCall.getId() : "";
                toolMessage = ToolMessage.builder()
                        .content(String.valueOf(rejectResult.toolResult()))
                        .toolCallId(toolCallId)
                        .build();
            }
            inputs.setToolMsg(toolMessage);
            return;
        }
        if (decision instanceof InterruptResult interruptResult) {
            throw new ToolInterruptException(interruptResult.request(), toolCall);
        }
    }

    /**
     * Extract resume input for the current tool call from the callback context.
     *
     * @param ctx        callback context
     * @param toolCallId current tool call id
     * @return matched user input or null
     */
    @SuppressWarnings("unchecked")
    private Object getUserInput(AgentCallbackContext ctx, String toolCallId) {
        Map<String, Object> extra = ctx.getExtra();
        if (extra == null) {
            return null;
        }
        Object rawInput = extra.get(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.RESUME_USER_INPUT_KEY);
        if (rawInput == null) {
            return null;
        }
        if (rawInput instanceof InteractiveInput interactiveInput) {
            Map<String, Object> userInputs = interactiveInput.getUserInputs();
            if (toolCallId != null && !toolCallId.isEmpty() && userInputs.containsKey(toolCallId)) {
                return userInputs.get(toolCallId);
            }
            return interactiveInput.getRawInputs();
        }
        if (rawInput instanceof Map<?, ?> map) {
            if (toolCallId != null && !toolCallId.isEmpty() && map.containsKey(toolCallId)) {
                return map.get(toolCallId);
            }
            return rawInput;
        }
        return rawInput;
    }

    // ── ask request building ────────────────────────────────────────

    /**
     * Build interrupt request. For structured questions, the questions data
     * flows through {@code ToolCallInterruptRequest.tool_args} (preserved by the
     * interrupt handler). No need to attach questions to InterruptRequest
     * itself since {@code from_tool_call()} does not copy extra fields.
     *
     * @param toolCall originating tool call; may be null
     * @return ask-user interrupt request
     */
    private AskUserRail.AskUserRequest buildAskRequest(ToolCall toolCall) {
        Map<String, Object> args = parseToolArgs(toolCall);
        Object questionsObj = args.get("questions");
        List<Map<String, Object>> questions = questionsObj instanceof List<?> list
                ? castToListOfMaps(list)
                : Collections.emptyList();

        String interruptId = toolCall != null && toolCall.getId() != null && !toolCall.getId().isBlank()
                ? toolCall.getId()
                : "ask_user_interrupt";

        Map<String, Object> context = new LinkedHashMap<>();
        context.put("tool_call_id", interruptId);
        context.put("tool_name", "ask_user");

        AskUserRail.AskUserRequest request = new AskUserRail.AskUserRequest();
        request.putExtraField("interrupt_id", interruptId);
        request.setMessage(formatMessageFromQuestions(questions));
        request.setPayloadSchema(AskUserRail.AskUserPayload.toSchema());
        request.putExtraField("context", context);
        request.setQuestions(questions);
        return request;
    }

    /**
     * Extract questions data from tool call arguments.
     *
     * @param toolCall tool call; may be null
     * @return questions list or null when absent/invalid
     */
    public List<Map<String, Object>> extractQuestions(ToolCall toolCall) {
        if (toolCall == null) {
            return null;
        }
        Map<String, Object> args = parseToolArgs(toolCall);
        Object questions = args.get("questions");
        if (questions instanceof List<?> list && !list.isEmpty()) {
            return castToListOfMaps(list);
        }
        return null;
    }

    // ── tool args parsing ───────────────────────────────────────────

    /**
     * Parse tool call arguments to a map.
     *
     * @param toolCall tool call; may be null
     * @return parsed args map (never null)
     */
    private static Map<String, Object> parseToolArgs(ToolCall toolCall) {
        if (toolCall == null || toolCall.getArguments() == null || toolCall.getArguments().isBlank()) {
            return Collections.emptyMap();
        }
        String raw = toolCall.getArguments().trim();
        try {
            Map<String, Object> parsed = Json.parseMap(raw);
            return parsed != null ? parsed : Collections.emptyMap();
        } catch (RuntimeException ignored) {
            return Collections.emptyMap();
        }
    }

    // ── plain-path helpers (mirrors upstream AskUserRail) ───────────

    /**
     * Parse a user-input dict into an {@link AskUserRail.AskUserPayload}.
     *
     * @param userInput raw user input dict
     * @param toolCall  originating tool call
     * @return parsed payload
     */
    @SuppressWarnings("unchecked")
    private AskUserRail.AskUserPayload parseUserInputDict(Map<String, Object> userInput, ToolCall toolCall) {
        Object answersObj = userInput.get("answers");
        if (answersObj instanceof Map<?, ?> answersMap) {
            Map<String, String> answers = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : answersMap.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    answers.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                }
            }
            return new AskUserRail.AskUserPayload(answers);
        }
        List<Map<String, Object>> questions = castToListOfMaps(
                parseToolArgs(toolCall).get("questions"));
        if (questions != null && questions.size() == 1 && userInput.containsKey("answer")) {
            String firstQuestion = stringField(questions.get(0), "question");
            Map<String, String> answers = new LinkedHashMap<>();
            answers.put(firstQuestion, String.valueOf(userInput.get("answer")));
            return new AskUserRail.AskUserPayload(answers);
        }
        return new AskUserRail.AskUserPayload();
    }

    /**
     * Format the tool result in Claude Code style for a plain (non-structured) call.
     *
     * @param toolCall originating tool call
     * @param payload  parsed answers
     * @return formatted tool result string
     */
    private String formatToolResult(ToolCall toolCall, AskUserRail.AskUserPayload payload) {
        List<Map<String, Object>> questions = castToListOfMaps(parseToolArgs(toolCall).get("questions"));
        if (questions == null || questions.isEmpty()) {
            return String.valueOf(payload.answers());
        }
        List<String> answerParts = new ArrayList<>();
        for (Map<String, Object> question : questions) {
            String questionText = stringField(question, "question");
            String answerValue = payload.answers().getOrDefault(questionText, "");
            answerParts.add("\"" + questionText + "\"=\"" + answerValue + "\"");
        }
        return "User has answered your questions: " + String.join(", ", answerParts)
                + ". You can now continue with the user's answers in mind.";
    }

    /**
     * Render structured questions into a human-readable interrupt message.
     *
     * @param questions normalized ask_user questions; may be null/empty
     * @return concatenated message, or empty string when there is no usable content
     */
    private static String formatMessageFromQuestions(List<Map<String, Object>> questions) {
        if (questions == null || questions.isEmpty()) {
            return "";
        }
        List<String> blocks = new ArrayList<>();
        for (Map<String, Object> question : questions) {
            if (question == null || question.isEmpty()) {
                continue;
            }
            StringBuilder block = new StringBuilder();
            String header = stringField(question, "header").trim();
            String questionText = stringField(question, "question").trim();
            if (!header.isEmpty() && !questionText.isEmpty()) {
                block.append('[').append(header).append("] ").append(questionText);
            } else if (!questionText.isEmpty()) {
                block.append(questionText);
            } else if (!header.isEmpty()) {
                block.append(header);
            }

            Object optionsObj = question.get("options");
            if (optionsObj instanceof List<?> options && !options.isEmpty()) {
                List<String> optionLines = new ArrayList<>();
                for (Object option : options) {
                    String line = formatOptionLine(option);
                    if (!line.isEmpty()) {
                        optionLines.add(line);
                    }
                }
                if (!optionLines.isEmpty()) {
                    if (block.length() > 0) {
                        block.append('\n');
                    }
                    block.append(String.join("\n", optionLines));
                }
            }

            Object multiSelect = question.get("multi_select");
            if (Boolean.TRUE.equals(multiSelect)
                    || "true".equalsIgnoreCase(String.valueOf(multiSelect))) {
                if (block.length() > 0) {
                    block.append('\n');
                }
                block.append("(multi-select)");
            }

            if (block.length() > 0) {
                blocks.add(block.toString());
            }
        }
        return String.join("\n\n", blocks);
    }

    private static String formatOptionLine(Object option) {
        if (option instanceof Map<?, ?> map) {
            Map<String, Object> optionMap = castStringObjectMap(map);
            String label = stringField(optionMap, "label").trim();
            String description = stringField(optionMap, "description").trim();
            if (!label.isEmpty() && !description.isEmpty()) {
                return "- " + label + ": " + description;
            }
            if (!label.isEmpty()) {
                return "- " + label;
            }
            if (!description.isEmpty()) {
                return "- " + description;
            }
            return "";
        }
        if (option == null) {
            return "";
        }
        String text = String.valueOf(option).trim();
        return text.isEmpty() ? "" : "- " + text;
    }

    // ── agent reflection helpers ───────────────────────────────────

    /**
     * Resolve the agent card id for tool-id qualification.
     *
     * @param agent owning agent
     * @return agent card id or null
     */
    private String resolveAgentId(Object agent) {
        if (agent == null) {
            return null;
        }
        Object card = resolveAttribute(agent, "card");
        if (card == null) {
            return null;
        }
        Object id = resolveAttribute(card, "id");
        return id instanceof String s && !s.isEmpty() ? s : null;
    }

    /**
     * Register a tool ability on the agent via its ability manager.
     *
     * @param agent owning agent
     * @param card  tool card
     * @param tool  tool instance
     */
    private void registerAbility(Object agent, ToolCard card, Tool tool) {
        if (agent == null) {
            return;
        }
        Object abilityManager = resolveAttribute(agent, "abilityManager");
        if (abilityManager == null) {
            abilityManager = resolveAttribute(agent, "ability_manager");
        }
        if (abilityManager == null) {
            LOG.warn("[StructuredAskUserRail] agent has no ability manager; "
                    + "structured tool registration skipped");
            return;
        }
        invokeMethod(abilityManager, "addAbility", new Class<?>[]{ToolCard.class, Tool.class},
                new Object[]{card, tool});
    }

    /**
     * Remove a tool ability from the agent's ability manager by name.
     *
     * @param abilityManager ability manager instance
     * @param name           tool name
     */
    private void removeAbility(Object abilityManager, String name) {
        invokeMethod(abilityManager, "removeAbility", new Class<?>[]{String.class}, new Object[]{name});
    }

    /**
     * Read a declared field from an object via reflection.
     *
     * @param obj   target object
     * @param name  field name (Java or snake_case style)
     * @return field value or null
     */
    private static Object resolveAttribute(Object obj, String name) {
        if (obj == null) {
            return null;
        }
        try {
            var field = obj.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(obj);
        } catch (NoSuchFieldException ignored) {
            return null;
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    /**
     * Invoke a method on an object via reflection, swallowing errors.
     *
     * @param target       target object
     * @param methodName   method name
     * @param paramTypes   parameter types
     * @param args         arguments
     */
    private static void invokeMethod(Object target, String methodName, Class<?>[] paramTypes, Object[] args) {
        if (target == null) {
            return;
        }
        try {
            var method = target.getClass().getDeclaredMethod(methodName, paramTypes);
            method.setAccessible(true);
            method.invoke(target, args);
        } catch (Exception e) {
            LOG.warn("[StructuredAskUserRail] {} invocation failed: {}", methodName, e.getMessage());
        }
    }

    // ── map/list coercion helpers ───────────────────────────────────

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castStringObjectMap(Map<?, ?> map) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castToListOfMaps(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return null;
        }
        List<Map<String, Object>> normalized = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                normalized.add(castStringObjectMap(map));
            } else if (item != null) {
                Map<String, Object> wrapper = new LinkedHashMap<>();
                wrapper.put("question", String.valueOf(item));
                normalized.add(wrapper);
            }
        }
        return normalized;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toAnswersMap(Object answersObj) {
        Map<String, Object> answers = new LinkedHashMap<>();
        if (answersObj instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    answers.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
        }
        return answers;
    }

    private static String toValueText(Object selected) {
        if (selected == null) {
            return "";
        }
        if (selected instanceof String s) {
            return s;
        }
        if (selected instanceof List<?> list) {
            List<String> parts = new ArrayList<>();
            for (Object item : list) {
                if (item != null) {
                    parts.add(String.valueOf(item));
                }
            }
            return String.join(", ", parts);
        }
        return String.valueOf(selected);
    }

    private static String stringField(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    // =========================================================================
    // StructuredAskUserPayload
    // =========================================================================

    /**
     * Payload for structured user answers.
     *
     * <p>Translates {@code ask_user_rail.py::StructuredAskUserPayload}.
     *
     * <p>{@code answers} maps question text to selected option label(s).
     * Value is a {@code String} for single-select, or {@code List<String>} for multi-select.
     */
    public static final class StructuredAskUserPayload {
        private final Map<String, Object> answers;

        private StructuredAskUserPayload(Map<String, Object> answers) {
            this.answers = answers != null ? new LinkedHashMap<>(answers) : new LinkedHashMap<>();
        }

        /**
         * Build a payload from an answers map.
         *
         * @param answers question-to-selection map
         * @return new payload
         */
        public static StructuredAskUserPayload fromAnswers(Map<String, Object> answers) {
            return new StructuredAskUserPayload(answers);
        }

        /**
         * Return a defensive copy of the answers map.
         *
         * @return answers map
         */
        public Map<String, Object> getAnswers() {
            return new LinkedHashMap<>(answers);
        }
    }

    // =========================================================================
    // StructuredAskUserTool
    // =========================================================================

    /**
     * AskUser tool with extended schema supporting structured questions.
     *
     * <p>Translates {@code ask_user_rail.py::StructuredAskUserTool}.
     *
     * <p>The tool card carries the extended {@code inputParams} JSON schema that
     * advertises the optional {@code questions} parameter to the LLM. The tool
     * itself is a no-op — the rail intercepts the call before it runs.
     */
    public static final class StructuredAskUserTool extends Tool {

        /**
         * Construct an extended ask-user tool.
         *
         * @param language target language ("cn" or "en")
         * @param agentId  agent id used to qualify the tool id
         */
        public StructuredAskUserTool(String language, String agentId) {
            super(buildCard(language, agentId));
        }

        private static ToolCard buildCard(String language, String agentId) {
            String resolvedLanguage = (language != null && !language.isBlank()) ? language : "cn";
            Map<String, Object> inputParams = "en".equals(resolvedLanguage)
                    ? extendedInputParamsEn()
                    : extendedInputParamsCn();
            String description = "en".equals(resolvedLanguage)
                    ? extendedDescriptionEn()
                    : extendedDescriptionCn();
            String finalToolId = (agentId != null && !agentId.isEmpty())
                    ? "ask_user_" + agentId
                    : "ask_user_" + UUID.randomUUID().toString().replace("-", "");
            return ToolCard.builder()
                    .id(finalToolId)
                    .name("ask_user")
                    .description(description)
                    .inputParams(inputParams)
                    .build();
        }

        /**
         * No-op invoke; the rail intercepts the call before it runs.
         *
         * @param inputs inputs
         * @param kwargs kwargs
         * @return empty map
         */
        @Override
        public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) {
            return new LinkedHashMap<>();
        }

        /**
         * No-op stream; the rail intercepts the call before it runs.
         *
         * @param inputs inputs
         * @param kwargs kwargs
         * @return empty iterator
         */
        @Override
        public java.util.Iterator<Object> stream(Map<String, Object> inputs, Map<String, Object> kwargs) {
            return Collections.emptyIterator();
        }
    }

    // =========================================================================
    // Extended input schemas (verbatim prompt texts)
    // =========================================================================

    private static Map<String, Object> questionsItemSchema() {
        Map<String, Object> labelProp = new LinkedHashMap<>();
        labelProp.put("type", "string");
        labelProp.put("minLength", 1);
        labelProp.put("description", "Display text for this option (1-5 words).");

        Map<String, Object> descriptionProp = new LinkedHashMap<>();
        descriptionProp.put("type", "string");
        descriptionProp.put("description", "Explanation of what this option means.");

        Map<String, Object> previewProp = new LinkedHashMap<>();
        previewProp.put("type", "string");
        previewProp.put("description",
                "Optional preview content rendered beside this option when "
                        + "comparing concrete artifacts the user should visually compare "
                        + "(e.g. ASCII mockups, code snippets). Markdown is supported; "
                        + "use fenced code blocks for monospace mockups so alignment is "
                        + "preserved. Only rendered for single-select questions; ignored "
                        + "for multi-select.");

        Map<String, Object> itemProperties = new LinkedHashMap<>();
        itemProperties.put("label", labelProp);
        itemProperties.put("description", descriptionProp);
        itemProperties.put("preview", previewProp);

        Map<String, Object> itemSchema = new LinkedHashMap<>();
        itemSchema.put("type", "object");
        itemSchema.put("properties", itemProperties);
        itemSchema.put("required", List.of("label"));

        Map<String, Object> anyOfZero = new LinkedHashMap<>();
        anyOfZero.put("maxItems", 0);

        Map<String, Object> anyOfTwo = new LinkedHashMap<>();
        anyOfTwo.put("minItems", 2);

        Map<String, Object> optionsProp = new LinkedHashMap<>();
        optionsProp.put("type", "array");
        optionsProp.put("description", "Available choices for this question (2-4 items).");
        optionsProp.put("maxItems", 4);
        optionsProp.put("anyOf", List.of(anyOfZero, anyOfTwo));
        optionsProp.put("items", itemSchema);

        Map<String, Object> questionProp = new LinkedHashMap<>();
        questionProp.put("type", "string");
        questionProp.put("minLength", 1);
        questionProp.put("description", "The question to present to the user.");

        Map<String, Object> headerProp = new LinkedHashMap<>();
        headerProp.put("type", "string");
        headerProp.put("description", "A short label displayed as a chip/tag.");

        Map<String, Object> multiSelectProp = new LinkedHashMap<>();
        multiSelectProp.put("type", "boolean");
        multiSelectProp.put("default", false);
        multiSelectProp.put("description", "Allow multiple selections instead of just one.");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("question", questionProp);
        properties.put("header", headerProp);
        properties.put("options", optionsProp);
        properties.put("multi_select", multiSelectProp);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("question"));
        return schema;
    }

    private static Map<String, Object> extendedInputParamsEn() {
        Map<String, Object> queryProp = new LinkedHashMap<>();
        queryProp.put("type", "string");
        queryProp.put("description", "The question to present to the user (required).");

        Map<String, Object> questionsProp = new LinkedHashMap<>();
        questionsProp.put("type", "array");
        questionsProp.put("description",
                "Structured questions with selectable options. "
                        + "Use this when you want the user to choose from predefined options "
                        + "instead of typing free text. Ask at most 4 questions per call. "
                        + "Omit options for free-text input; otherwise provide 2-4 options. "
                        + "The user can always select 'Other' for custom input.");
        questionsProp.put("items", questionsItemSchema());
        questionsProp.put("maxItems", MAX_STRUCTURED_QUESTIONS);

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("query", queryProp);
        properties.put("questions", questionsProp);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("query"));
        return schema;
    }

    private static Map<String, Object> extendedInputParamsCn() {
        Map<String, Object> queryProp = new LinkedHashMap<>();
        queryProp.put("type", "string");
        queryProp.put("description", "向用户展示的问题（必填）。");

        Map<String, Object> questionsProp = new LinkedHashMap<>();
        questionsProp.put("type", "array");
        questionsProp.put("description",
                "带选项的结构化问题。当希望用户从预定义选项中选择而非自由输入时使用。"
                        + "每次调用最多询问 4 个问题。"
                        + "自由输入题不提供选项；否则必须提供 2-4 个选项。"
                        + "用户始终可以选择「其他」进行自定义输入。");
        questionsProp.put("items", questionsItemSchema());
        questionsProp.put("maxItems", MAX_STRUCTURED_QUESTIONS);

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("query", queryProp);
        properties.put("questions", questionsProp);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("query"));
        return schema;
    }

    private static String extendedDescriptionEn() {
        return "Interrupts execution and requests input from the user. "
                + "Supports two modes:\n"
                + "1. Plain query (free-text): pass only `query` — the user types their answer.\n"
                + "2. Structured questions (multi-choice): pass `query` + `questions` — "
                + "the user selects from predefined options. "
                + "Use `questions` when you want the user to choose between specific options "
                + "(e.g., 'Apply update' vs 'Skip'). Ask at most 4 questions per call. "
                + "Omit options for free-text input; otherwise provide 2-4 options. "
                + "For single-select questions, an option may carry a `preview` (markdown, "
                + "e.g. fenced code block ASCII mockup) shown beside it to compare concrete "
                + "artifacts; use it only when a visual comparison helps the user decide.";
    }

    private static String extendedDescriptionCn() {
        return "中断执行并向用户请求输入。支持两种模式：\n"
                + "1. 纯文本查询：只传 `query` —— 用户自由输入回答。\n"
                + "2. 结构化选项：传 `query` + `questions` —— 用户从预定义选项中选择。"
                + "当你希望用户在特定选项间做选择时（如「应用更新」vs「跳过」）使用 `questions`。"
                + "每次调用最多询问 4 个问题。自由输入题不提供选项；否则必须提供 2-4 个选项。"
                + "对于单选问题，选项可携带 `preview`（markdown，"
                + "如带围栏代码块的 ASCII mockup）展示在选项旁，用于对比具体产物；"
                + "仅在视觉对比有助于用户决策时使用。";
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.llmchain;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.util.TemplateRenderer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Locale;
import java.util.Optional;

/**
 * Prompt assembly helpers (Python {@code _get_model_input} / history / format / memory / vision).
 *
 * @since 2026-08-26
 */
final class LlmChainPrompt {
    /**
     * Python {@code json.loads} rejects trailing content; Jackson tolerates it by default, which
     * would let {@code {"a":1} 好的} extract even though it is not "the whole text". Same switch as
     * {@code FlowStreamTransformEngine}.
     */
    private static final ObjectMapper MAPPER =
            new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String MEMORY_MESSAGE = "memory_message";
    private static final Map<String, String> ROLE_MAP =
            Map.of("user", "用户", "assistant", "助手", "system", "系统");
    private static final Map<String, String> MESSAGE_TYPE_TO_ROLE =
            Map.of("human", "user", "ai", "assistant", "system", "system");

    private static final Pattern PLACEHOLDER_FIND = Pattern.compile("\\{\\{([^{}]*)\\}\\}");
    private static final Pattern PLACEHOLDER_SAFE =
            Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*(\\.[a-zA-Z_][a-zA-Z0-9_]*)*$");
    private static final Pattern REPR_CONTENT =
            Pattern.compile("content=('(?:\\\\.|[^'])*'|\"(?:\\\\.|[^\"])*\")", Pattern.DOTALL);
    private static final Pattern FENCED_JSON =
            Pattern.compile("```(?:json)?\\s*\\n?(.*?)\\n?```", Pattern.DOTALL);

    /**
     * Leading closed {@code <think>...</think>} protocol wrappers (case-insensitive). Only matches
     * at the start of the string so legitimate {@code <think>} text inside JSON is preserved.
     */
    private static final Pattern LEADING_THINK_BLOCK =
            Pattern.compile(
                    "^\\s*<think>[\\s\\S]*?</think>",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /**
     * Leading unclosed {@code <think>} open tag only (exact name, not {@code <thinking>}). Models
     * often emit reasoning without {@code </think>}; dropping the open tag exposes the body for
     * downstream intent/JSON consumers (Studio trial run already surfaces the bare answer).
     */
    private static final Pattern LEADING_THINK_OPEN =
            Pattern.compile("^\\s*<think(?![A-Za-z0-9_:-])>", Pattern.CASE_INSENSITIVE);

    /** Any linebreak ({@code \\R}) — avoid hard-coded {@code \\n}/{@code \\r} (G.TYP.07). */
    private static final Pattern ANY_LINE_BREAK = Pattern.compile("\\R");

    /** Python {@code StatusCode.WORKFLOW_COMPONENT_EXECUTION_ERROR}. */
    private static final int WORKFLOW_COMPONENT_EXECUTION_ERROR = 100054;

    /** Python {@code StatusCode.PROMPT_ASSEMBLER_INPUT_KEY_ERROR.errmsg}. */
    private static final String PROMPT_ASSEMBLER_INPUT_KEY_ERROR =
            "Missing or unexpected key-value pairs passed in as arguments for the assembler"
                    + " or variable when updating";

    private LlmChainPrompt() {}

    static void processInputs(LlmChainConfig config, Map<String, Object> inputs, ModelContext context) {
        if (!config.enableHistory()) {
            inputs.put("CHAT_HISTORY", "");
            return;
        }
        List<Map<String, Object>> chatHistory = getChatHistory(context);
        StringBuilder full = new StringBuilder();
        for (Map<String, Object> history : truncateHistoryByTurn(chatHistory, config.historySize())) {
            full.append(ROLE_MAP.getOrDefault(str(history.get("role")), "用户"))
                    .append("：")
                    .append(str(history.get("content")))
                    .append('\n');
        }
        inputs.put("CHAT_HISTORY", full.toString());
    }

    static List<BaseMessage> getModelInput(
            LlmChainConfig config,
            Map<String, Object> inputs,
            ModelContext context,
            NodeSessionApi session) {
        String userPrompt;
        try {
            String template = config.userTemplate();
            validatePromptTemplate(template);
            userPrompt = renderPrompt(template, inputs);
        } catch (NodeExecutionException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new NodeExecutionException(
                    config.nodeId(),
                    LlmChainConfig.JIUWEN_LLM_TYPE,
                    NodeCauseCode.NODE_CONFIG_INVALID,
                    "Failed to assemble llm template",
                    e);
        }

        String systemPrompt = null;
        String systemTemplate = config.systemTemplateOrNull();
        if (systemTemplate != null && !systemTemplate.isBlank()) {
            try {
                validatePromptTemplate(systemTemplate);
                systemPrompt = renderPrompt(systemTemplate, inputs);
            } catch (NodeExecutionException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new NodeExecutionException(
                        config.nodeId(),
                        LlmChainConfig.JIUWEN_LLM_TYPE,
                        NodeCauseCode.NODE_CONFIG_INVALID,
                        "Failed to assemble llm template",
                        e);
            }
        }

        List<Map<String, Object>> messageDicts;
        if (config.enableHistory()) {
            messageDicts = getHistory(config, userPrompt, systemPrompt, context);
        } else {
            messageDicts = new ArrayList<>();
            if (systemPrompt != null && !systemPrompt.isBlank()) {
                messageDicts.add(Map.of("role", "system", "content", systemPrompt));
            }
            messageDicts.add(mutableMsg("user", userPrompt));
        }

        insertMemoryMessage(config, messageDicts, inputs, session);
        messageDicts = applyFormatInstructions(config, messageDicts);
        messageDicts = getVision(config, messageDicts, inputs);
        return toBaseMessages(messageDicts);
    }

    static Map<String, Object> formatResponse(
            LlmChainConfig config, String content, String responseType, String reasoningContent) {
        // Studio keeps CoT on reasoning_content and surfaces the bare answer on content.
        // Field models often put CoT stubs in content instead — fall back to reasoning when needed.
        String cleaned = resolveModelAnswerText(content, reasoningContent);
        List<Map<String, Object>> outputs = config.outputs();
        Map<String, Object> result = new LinkedHashMap<>();
        if ("json".equals(responseType)) {
            Map<String, Object> parsed = strictExtractJson(cleaned);
            for (Map<String, Object> output : outputs) {
                String outputId = str(output.get("id"));
                if (outputId.isBlank()) {
                    continue;
                }
                if ("reasoning_content".equals(outputId) && reasoningContent != null) {
                    result.put(outputId, reasoningContent);
                } else if (parsed != null && parsed.containsKey(outputId)) {
                    result.put(outputId, parsed.get(outputId));
                } else {
                    result.put(outputId, cleaned);
                }
            }
        } else {
            for (Map<String, Object> output : outputs) {
                String outputId = str(output.get("id"));
                if (outputId.isBlank()) {
                    continue;
                }
                if ("reasoning_content".equals(outputId) && reasoningContent != null) {
                    result.put(outputId, reasoningContent);
                } else {
                    result.put(outputId, cleaned);
                }
            }
        }
        if (result.isEmpty()) {
            result.put("raw_output", cleaned);
        }
        return result;
    }

    /**
     * Pick the text that should feed workflow outputs ({@code judgementLLM}, {@code raw_output}, …).
     * Prefer stripped {@code content}; when that looks like an unusable CoT stub (e.g. onsite
     * {@code 首先，用户}) and {@code reasoningContent} carries a real answer, use the reasoning
     * channel — same split Studio relies on.
     *
     * @param content raw model content (may be null)
     * @param reasoningContent separate reasoning channel (may be null)
     * @return best-effort answer text for downstream mapping
     */
    static String resolveModelAnswerText(String content, String reasoningContent) {
        String cleaned = stripThinkTags(content);
        if (!isUnusableModelAnswer(cleaned)) {
            return cleaned;
        }
        if (reasoningContent == null || reasoningContent.isBlank()) {
            return cleaned;
        }
        String fromReasoning = stripThinkTags(reasoningContent);
        // Reasoning may be bare CoT without <think>; still prefer a trailing short label / JSON.
        fromReasoning = preferTrailingAnswerLine(fromReasoning);
        if (!isUnusableModelAnswer(fromReasoning)) {
            return fromReasoning;
        }
        return cleaned;
    }

    /**
     * Whether stripped model text is too incomplete for intent / menu mapping (CoT preamble stub).
     *
     * @param text stripped candidate (may be null)
     * @return true when workflow should not treat this as the final answer
     */
    static boolean isUnusableModelAnswer(String text) {
        if (text == null || text.isBlank()) {
            return true;
        }
        String t = text.strip();
        if (t.regionMatches(true, 0, "<think>", 0, 7)) {
            return true;
        }
        // Short CoT openers seen onsite when generation / channel split leaves only the preamble.
        if (t.length() <= 40) {
            if (t.startsWith("首先") || t.startsWith("让我")) {
                return true;
            }
            String lower = t.toLowerCase(Locale.ROOT);
            if (lower.startsWith("first,") || lower.startsWith("first ") || lower.startsWith("the user")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Remove leading {@code <think>} protocol wrappers from model content so downstream code nodes
     * can {@code json.loads} fields such as {@code paramExtractionFromModels}. Does not touch the
     * separate {@code reasoning_content} channel and does not strip tags that appear after the body
     * starts (e.g. inside JSON strings). Closed {@code <think>...</think>} blocks are dropped
     * entirely; an unclosed leading {@code <think>} drops the open tag and, when the remainder is
     * CoT preamble plus a short final line (or a trailing JSON object), keeps that trailing answer
     * so intent mapping / {@code json.loads} are not fed the full reasoning blob (field models often
     * omit {@code </think>}).
     *
     * @param content raw model content (may be null)
     * @return content without leading think wrappers; null/blank unchanged
     * @since 0.1.0
     */
    static String stripThinkTags(String content) {
        if (content == null || content.isEmpty()) {
            return content;
        }
        if (content.indexOf('<') < 0) {
            return content;
        }
        String out = content;
        while (true) {
            Matcher match = LEADING_THINK_BLOCK.matcher(out);
            if (!match.find() || match.start() != 0) {
                break;
            }
            out = out.substring(match.end());
        }
        boolean strippedUnclosedOpen = false;
        Matcher open = LEADING_THINK_OPEN.matcher(out);
        if (open.find() && open.start() == 0) {
            out = out.substring(open.end());
            strippedUnclosedOpen = true;
        }
        out = out.strip();
        if (strippedUnclosedOpen) {
            out = preferTrailingAnswerLine(out);
        }
        return out;
    }

    /**
     * After an unclosed {@code <think>} open tag is removed, models often leave a long CoT body with
     * the real answer on the last non-empty line (intent label or a JSON object). Prefer that line
     * when there is a longer preamble; leave single-line / short bodies unchanged.
     *
     * @param text body after open-tag strip (may be blank)
     * @return trailing answer line or {@code text}
     */
    private static String preferTrailingAnswerLine(String text) {
        if (text == null || text.isEmpty() || !ANY_LINE_BREAK.matcher(text).find()) {
            return text;
        }
        String last = "";
        int nonEmpty = 0;
        for (String line : ANY_LINE_BREAK.split(text, -1)) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) {
                last = trimmed;
                nonEmpty++;
            }
        }
        if (last.isEmpty() || nonEmpty < 2) {
            return text;
        }
        boolean jsonish = last.startsWith("{") || last.startsWith("[");
        if (!jsonish && last.length() > 64) {
            return text;
        }
        return last;
    }

    /**
     * Python {@code llm_chain._extract_json} — the whole (stripped) text must parse as a JSON
     * object, or a single {@code ```}/{@code ```json} fence must wrap one. There is deliberately no
     * scan for an embedded object (no first-{@code {} to last-{@code }} truncation) and no Python
     * literal fallback: anything else yields an empty map, which makes every configured output keep
     * the raw model text. The looser {@code QuestionerLlmExtractor.parseJsonObject} chain stays in
     * use for Questioner, whose extraction contract is intentionally more forgiving.
     *
     * @param text raw model text
     * @return parsed object, or empty when nothing extractable
     * @since 0.1.0
     */
    static Map<String, Object> strictExtractJson(String text) {
        if (text == null || text.isBlank()) {
            return Map.of();
        }
        // Leading reasoning wrapper + trailing JSON object (ISSUE close path).
        String stripped = stripThinkTags(text);
        if (stripped == null || stripped.isBlank()) {
            return Map.of();
        }
        Optional<Map<String, Object>> direct = readJsonObject(stripped);
        if (direct.isPresent()) {
            return direct.get();
        }
        Matcher match = FENCED_JSON.matcher(stripped.strip());
        if (match.find()) {
            Optional<Map<String, Object>> fenced = readJsonObject(match.group(1).strip());
            if (fenced.isPresent()) {
                return fenced.get();
            }
        }
        return Map.of();
    }

    /**
     * Whole-string JSON object parse — Python {@code json.loads} restricted to {@code dict}.
     *
     * @param text candidate JSON text
     * @return parsed object, or {@link Optional#empty()} when not a JSON object
     */
    private static Optional<Map<String, Object>> readJsonObject(String text) {
        try {
            Object parsed = MAPPER.readValue(text, Object.class);
            if (parsed instanceof Map<?, ?> m) {
                Map<String, Object> out = new LinkedHashMap<>();
                m.forEach((k, v) -> out.put(String.valueOf(k), v));
                return Optional.of(out);
            }
        } catch (JsonProcessingException ignored) {
            // not JSON — Python json.JSONDecodeError
        }
        return Optional.empty();
    }

    static List<Map<String, Object>> applyFormatInstructions(
            LlmChainConfig config, List<Map<String, Object>> messages) {
        Map<String, Object> responseFormat = config.responseFormat();
        String resType = str(responseFormat.getOrDefault("type", "text"));
        if ("text".equals(resType)) {
            return messages;
        }
        int lastUserIdx = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if ("user".equals(str(messages.get(i).get("role")))) {
                lastUserIdx = i;
                break;
            }
        }
        if (lastUserIdx < 0) {
            return messages;
        }
        String instruction = resolveFormatInstruction(responseFormat, resType);
        if (instruction == null || instruction.isBlank()) {
            return messages;
        }
        String userContent = str(messages.get(lastUserIdx).get("content"));
        Map<String, Object> updated = new LinkedHashMap<>(messages.get(lastUserIdx));
        updated.put("content", instruction.replace("${query}", userContent));
        List<Map<String, Object>> out = new ArrayList<>(messages);
        out.set(lastUserIdx, updated);
        return out;
    }

    private static String resolveFormatInstruction(Map<String, Object> responseFormat, String resType) {
        if ("markdown".equals(resType)) {
            String instruction = str(responseFormat.get("markdownInstruction"));
            if (instruction.isBlank()) {
                instruction =
                        "Please return the answer in markdown format.\n"
                                + "- For headings, use number signs (#).\n"
                                + "- For list items, start with dashes (-).\n"
                                + "- To emphasize text, wrap it with asterisks (*).\n"
                                + "- For code or commands, surround them with backticks (`).\n"
                                + "- For quoted text, use greater than signs (>).\n"
                                + "- For links, wrap the text in square brackets [], "
                                + "followed by the URL in parentheses ().\n"
                                + "- For images, use square brackets [] for the alt text, "
                                + "followed by the image URL in parentheses ().\n"
                                + "The question is: ${query}.";
            }
            return instruction;
        }
        if ("json".equals(resType)) {
            String instruction = str(responseFormat.get("jsonInstruction"));
            if (instruction.isBlank()) {
                instruction =
                        "Carefully consider the user's question to ensure your answer "
                                + "is logical and makes sense.\n"
                                + "- Make sure your explanation is concise and easy to understand, "
                                + "not verbose.\n"
                                + "- Strictly return the answer in a valid json format only, and "
                                + "\"DO NOT ADD ANY COMMENTS BEFORE OR AFTER IT\".\n"
                                + "The question is: ${query}.";
            }
            return instruction;
        }
        return "";
    }

    static void validatePromptTemplate(String template) {
        if (template == null || template.isBlank()) {
        return;
    }
        Matcher matcher = PLACEHOLDER_FIND.matcher(template);
        while (matcher.find()) {
            String placeholder = matcher.group(1).strip();
            if (placeholder.isBlank()
                    || placeholder.contains("__")
                    || !PLACEHOLDER_SAFE.matcher(placeholder).matches()) {
                throw new IllegalArgumentException("Invalid or dangerous placeholder: '" + placeholder + "'");
            }
        }
    }

    static String normalizeTemplatePlaceholders(String template) {
        return PLACEHOLDER_FIND.matcher(template).replaceAll(m -> "{{" + m.group(1).strip() + "}}");
    }

    static String renderPrompt(String template, Map<String, Object> inputs) {
        String result = normalizeTemplatePlaceholders(template);
        for (Map.Entry<String, Object> e : inputs.entrySet()) {
            String placeholder = "{{" + e.getKey() + "}}";
            if (result.contains(placeholder)) {
                // Python _render_prompt substitutes with str(value): list/dict variables (the
                // intent workflow's {{history}}) must render as CPython repr — String.valueOf
                // produced {role=user, content=…} and made the prompt diverge from the oracle
                // (dryrun replay fingerprints no longer matched).
                result = result.replace(placeholder, TemplateRenderer.renderPython(e.getValue()));
            }
        }
        Matcher remaining = PLACEHOLDER_FIND.matcher(result);
        if (remaining.find()) {
            // L1#16 / oracle _render_prompt: WORKFLOW_COMPONENT_EXECUTION_ERROR (100054)
            // + PROMPT_ASSEMBLER_INPUT_KEY_ERROR.errmsg + root cause placeholder text.
            throw new NodeExecutionException(
                    "",
                    LlmChainConfig.JIUWEN_LLM_TYPE,
                    NodeCauseCode.NODE_INVOKE_FAILED,
                    PROMPT_ASSEMBLER_INPUT_KEY_ERROR
                            + ", root cause=Error parsing the placeholder `"
                            + remaining.group(1)
                            + "`. [pythonErrorCode="
                            + WORKFLOW_COMPONENT_EXECUTION_ERROR
                            + "]");
        }
        return result;
    }

    static List<Map<String, Object>> truncateHistoryByTurn(List<Map<String, Object>> chatHistory, int numTurns) {
        if (chatHistory == null || chatHistory.isEmpty() || numTurns <= 0) {
            return List.of();
        }
        int startIndex = 0;
        int userCount = 0;
        for (int i = chatHistory.size() - 1; i >= 0; i--) {
            if ("user".equals(str(chatHistory.get(i).get("role")))) {
                userCount++;
                if (userCount == numTurns) {
                    startIndex = i;
                    break;
                }
            }
        }
        if (userCount < numTurns) {
            return new ArrayList<>(chatHistory);
        }
        return new ArrayList<>(chatHistory.subList(startIndex, chatHistory.size()));
    }

    static List<Map<String, Object>> getChatHistory(ModelContext context) {
        if (context == null) {
            return List.of();
        }
        try {
            List<Map<String, Object>> out = new ArrayList<>();
            for (BaseMessage msg : context.getMessages()) {
                out.add(messageToDict(msg));
            }
            return out;
        } catch (NullPointerException | ClassCastException
            | IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException e) {
            return List.of();
        }
    }

    static Map<String, Object> messageToDict(Object msg) {
        if (msg instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        if (msg instanceof BaseMessage bm) {
            String role = bm.getRole() == null ? "" : bm.getRole();
            role = MESSAGE_TYPE_TO_ROLE.getOrDefault(role, role);
            return mutableMsg(role, bm.getContentAsString());
        }
        return mutableMsg("user", String.valueOf(msg));
    }

    private static List<Map<String, Object>> getHistory(
            LlmChainConfig config, String userPrompt, String systemPrompt, ModelContext context) {
        List<Map<String, Object>> chatHistory = getChatHistory(context);
        List<Map<String, Object>> messages = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            messages.add(mutableMsg("system", systemPrompt));
        }
        // Python extension LLM node (jiuwen/extension/workflow_node/llm_chain.py):
        // context history + rendered prompt appended as a new user message.
        for (Map<String, Object> history : truncateHistoryByTurn(chatHistory, config.historySize())) {
            String role = str(history.getOrDefault("role", "user"));
            String content = str(history.get("content"));
            if (("user".equals(role) || "assistant".equals(role) || "system".equals(role))
                    && content != null
                    && !content.isEmpty()) {
                messages.add(mutableMsg(role, content));
            }
        }
        messages.add(mutableMsg("user", userPrompt));
        return messages;
    }

    static void insertMemoryMessage(
            LlmChainConfig config,
            List<Map<String, Object>> messages,
            Map<String, Object> inputs,
            NodeSessionApi session) {
        Map<String, Object> memoryConf = config.memory();
        Object enable = memoryConf.get("enable");
        if (!(enable instanceof Boolean b && b)) {
            return;
        }
        Object memoryMsg = inputs.get(MEMORY_MESSAGE);
        if (memoryMsg == null && session != null) {
            try {
                memoryMsg = session.getGlobalState(MEMORY_MESSAGE);
                        } catch (IllegalStateException | ClassCastException
                    | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
                // mock
            }
        }
        if (memoryMsg == null && session != null) {
            memoryMsg = resolveMemoryFromState(session).orElse(null);
        }
        String memoryContent = extractMemoryContent(memoryMsg);
        if (memoryContent.isBlank()) {
            return;
        }
        int insertIndex = messages.size();
        for (int idx = messages.size() - 1; idx >= 0; idx--) {
            if ("user".equals(str(messages.get(idx).get("role")))) {
                insertIndex = idx;
                break;
            }
        }
        messages.add(insertIndex, mutableMsg("user", memoryContent));
    }

    private static Optional<Object> resolveMemoryFromState(NodeSessionApi session) {
        try {
            Map<String, Object> state = session.dumpState();
            if (state == null) {
                return Optional.empty();
            }
            Object memoryMsg = state.get(MEMORY_MESSAGE);
            if (memoryMsg != null) {
                return Optional.of(memoryMsg);
            }
            Object gs = state.get("global_state");
            if (gs instanceof Map<?, ?> gm) {
                return Optional.ofNullable(gm.get(MEMORY_MESSAGE));
            }
            return Optional.empty();
                } catch (IllegalStateException | ClassCastException
                    | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock
        }
        return Optional.empty();
    }

    static String extractMemoryContent(Object memoryMsg) {
        if (memoryMsg == null) {
        return "";
    }
        if (memoryMsg instanceof Map<?, ?> m) {
            Object c = m.get("content");
            return c == null ? "" : String.valueOf(c);
        }
        if (memoryMsg instanceof BaseMessage bm) {
            String c = bm.getContentAsString();
            return c == null ? "" : c;
        }
        if (!(memoryMsg instanceof String s)) {
            return "";
        }
        if (!s.startsWith("type=")) {
            return s;
        }
        Matcher match = REPR_CONTENT.matcher(s);
        if (!match.find()) {
            return s;
        }
        String quoted = match.group(1);
        if (quoted.length() >= 2) {
            return quoted.substring(1, quoted.length() - 1);
        }
        return quoted;
    }

    static List<Map<String, Object>> getVision(
            LlmChainConfig config, List<Map<String, Object>> messages, Map<String, Object> inputs) {
        if (!config.vlEnable()) {
            return messages;
        }
        List<Map<String, Object>> visionItems = new ArrayList<>();
        for (Map.Entry<String, Object> e : inputs.entrySet()) {
            String key = e.getKey().toLowerCase();
            if (key.contains("image_vision")) {
                collectVisionUrls(e.getValue(), "image_url", visionItems);
            }
            if (key.contains("video_vision")) {
                collectVisionUrls(e.getValue(), "video_url", visionItems);
            }
        }
        if (visionItems.isEmpty()) {
            return messages;
        }
        List<Map<String, Object>> out = new ArrayList<>(messages);
        for (int i = out.size() - 1; i >= 0; i--) {
            if ("user".equals(str(out.get(i).get("role")))) {
                List<Object> content = new ArrayList<>();
                content.add(Map.of("type", "text", "text", str(out.get(i).get("content"))));
                content.addAll(visionItems);
                Map<String, Object> updated = new LinkedHashMap<>(out.get(i));
                updated.put("content", content);
                out.set(i, updated);
                break;
            }
        }
        return out;
    }

    private static void collectVisionUrls(Object value, String type, List<Map<String, Object>> visionItems) {
        List<?> urls = value instanceof List<?> list ? list : List.of(value);
        for (Object url : urls) {
            if (url instanceof String s && !s.isBlank()) {
                visionItems.add(Map.of("type", type, type, Map.of("url", s)));
            }
        }
    }

    static void resolveVisionUrls(LlmChainConfig config, Map<String, Object> inputs) {
        if (!config.vlEnable()) {
        return;
    }
        for (String key : new ArrayList<>(inputs.keySet())) {
            if (!key.toLowerCase(Locale.ROOT).contains("image_vision")) {
                continue;
            }
            Object urls = inputs.get(key);
            List<?> list = urls instanceof List<?> l ? l : List.of(urls);
            List<Object> resolved = new ArrayList<>();
            for (Object url : list) {
                if (url instanceof String s && !s.isBlank()) {
                    resolved.add(resolveImageUrl(s));
                } else {
                    resolved.add(url);
                }
            }
            inputs.put(key, resolved);
        }
    }

    static String resolveImageUrl(String url) {
        if (url.startsWith("data:")) {
        return url;
    }
        try {
            java.net.http.HttpClient client =
                    java.net.http.HttpClient.newBuilder()
                            .connectTimeout(java.time.Duration.ofSeconds(30))
                            .build();
            java.net.http.HttpRequest request =
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                            .GET()
                            .timeout(java.time.Duration.ofSeconds(30))
                            .build();
            java.net.http.HttpResponse<byte[]> resp =
                    client.send(request, java.net.http.HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() >= 400) {
                return url;
            }
            String contentType =
                    resp.headers().firstValue("content-type").orElse("image/jpeg");
            if (contentType.contains(";")) {
                contentType = contentType.split(";", 2)[0].strip();
            }
            String b64 = java.util.Base64.getEncoder().encodeToString(resp.body());
            return "data:" + contentType + ";base64," + b64;
        } catch (IOException | InterruptedException e) {
            return url;
        }
    }

    /**
     * Controller-mode memory retrieve (Python {@code LLMChain._inject_retrieved_memory}).
     *
     * <p>Gating matches Python; happy path calls {@link MemoryPromptRetrieval#retrieveMemoryPrompt}
     * and inserts a user message before the last user turn. Production retrieval is currently a
     * no-op until {@code agent-core-memory-java} is available on the CI Maven mirror.
     *
     * @param messages messages
     * @param inputs inputs
     * @param session session
     * @since 0.1.0
     */
    static void injectRetrievedMemory(
            List<Map<String, Object>> messages, Map<String, Object> inputs, NodeSessionApi session) {
        if (session == null || messages == null) {
            return;
        }
        try {
            Object emr = session.getGlobalState("enable_memory_retrieve");
            if (emr == null || Boolean.FALSE.equals(emr) || "".equals(String.valueOf(emr))) {
                return;
            }
            Object scopeId = session.getGlobalState("memory_repo_id");
            if (scopeId == null || String.valueOf(scopeId).isBlank()) {
                return;
            }
            Object gvRaw = session.getGlobalState("global_variables");
            String userId = "";
            if (gvRaw instanceof Map<?, ?> gv) {
                userId = str(gv.get("userId"));
                if (userId.isBlank()) {
                    Object sys = gv.get("sys");
                    if (sys instanceof Map<?, ?> sysMap) {
                        userId = str(sysMap.get("userId"));
                    }
                }
            }
            if (userId.isBlank()) {
                return;
            }
            String query = inputs == null ? "" : str(inputs.get("query"));
            if (query.isBlank()) {
                return;
            }
            Optional<String> memoryPrompt =
                    MemoryPromptRetrieval.retrieveMemoryPrompt(userId, String.valueOf(scopeId), query);
            if (memoryPrompt.isEmpty()) {
                return;
            }
            int insertIndex = messages.size();
            for (int idx = messages.size() - 1; idx >= 0; idx--) {
                if ("user".equals(str(messages.get(idx).get("role")))) {
                    insertIndex = idx;
                    break;
                }
            }
            messages.add(insertIndex, mutableMsg("user", memoryPrompt.get()));
        } catch (IllegalStateException
                | IllegalArgumentException
                | NullPointerException
                | ClassCastException
                | UnsupportedOperationException
                | IndexOutOfBoundsException ignored) {
            // soft-fail — same as Python except-path
        }
    }

    static List<BaseMessage> toBaseMessages(List<Map<String, Object>> dicts) {
        List<BaseMessage> out = new ArrayList<>();
        for (Map<String, Object> m : dicts) {
            String role = str(m.get("role"));
            Object content = m.get("content");
            if ("system".equals(role)) {
                out.add(new SystemMessage(String.valueOf(content)));
            } else if ("assistant".equals(role)) {
                out.add(new com.openjiuwen.core.foundation.llm.schema.AssistantMessage(String.valueOf(content)));
            } else {
                UserMessage user = new UserMessage(content instanceof String s ? s : "");
                if (!(content instanceof String)) {
                    user.setContent(content);
                }
                out.add(user);
            }
        }
        return out;
    }

    private static Map<String, Object> mutableMsg(String role, Object content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        return m;
    }

    private static String htmlEscape(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#x27;");
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}

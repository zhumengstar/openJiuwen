/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.handler;

import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.util.PythonLiteralEval;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Missing-parameter extractor / questioner of the workflow handler, mirroring the Python
 * {@code jiuwen/controller/atomic_skills/extract_params.py:ExtractParams} Skill.
 *
 * <p>Given the required-but-missing workflow parameters, it extracts values from the LLM
 * (prompt hardcoded, oracle template equivalent) and falls back to a rule-based question when
 * extraction cannot complete (Python {@code extraction_rule_base_construction} /
 * {@code construct_question_based_on_rule}). v1 keeps the question construction rule-based
 * with an optional LLM extraction pass.</p>
 *
 * @since 0.1.1
 */
public class ExtractParamsQuestioner {
    /**
     * Python {@code ExtractParams.max_response} parity — ask-round bound. Beyond this many
     * unanswered questions the extractor gives up and the workflow proceeds with whatever was
     * extracted (W8: LLM extraction failing repeatedly must not loop the user forever).
     */
    private static final int MAX_ASK_ROUNDS = 20;
    private static final String ASK_COUNT_KEY = "ask_count";
    private static final Pattern MARKDOWN_FENCE =
            Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)\\s*```");

    /** Quoted strings (escape-aware) or a bare JSON keyword — see {@link #normalizeJsonKeywords}. */
    private static final Pattern JSON_KEYWORD_OR_STRING = Pattern.compile(
            "\"(?:[^\"\\\\]|\\\\.)*\"|'(?:[^'\\\\]|\\\\.)*'|\\b(true|false|null)\\b");

    private final ContextManager contextManager;
    private final ModelInvoker llm;

    /**
     * Python {@code ExtractParams(tools, llm, context_manager)} parity.
     *
     * @param llm LLM invoker, may be null (rule-based questions only)
     * @param contextManager context manager
     * @since 0.1.1
     */
    public ExtractParamsQuestioner(ModelInvoker llm, ContextManager contextManager) {
        this.llm = llm;
        this.contextManager = contextManager;
    }

    /**
     * contextManager.
     *
     * @return context manager
     * @since 0.1.1
     */
    public ContextManager getContextManager() {
        return contextManager;
    }

    /**
     * Python {@code ExtractParams.invoke(context)} parity — merge the missing parameters into
     * the per-workflow extraction state, attempt LLM extraction over the per-intent chat
     * history, then construct the question from whatever remains un-extracted.
     *
     * @param conversationId conversation id (Python {@code task_id})
     * @param workflowName workflow name
     * @param missingParams missing parameter name → description
     * @return extraction result
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public ExtractResult invoke(String conversationId, String workflowName,
            Map<String, Object> missingParams) {
        Map<String, Object> state = loadState(conversationId, workflowName);
        Map<String, Object> keyFields = (Map<String, Object>) state.get("key_fields");
        Map<String, Object> extractedFields = (Map<String, Object>) state.get("extracted_fields");
        if (keyFields == null) {
            keyFields = new LinkedHashMap<>();
        }
        if (extractedFields == null) {
            extractedFields = new LinkedHashMap<>();
        }
        // Python _handle_missing_params: task_state.key_fields_dict.update(missing_params_dict)
        keyFields.putAll(missingParams);

        // Python update_key_fields: extract from chat history — the oracle's single LLM pass
        // (extract_key_fields over get_message_by_intent), merged into
        // extracted_key_fields_dict. No context-free "fresh" pass: the oracle has no such
        // call and a prompt without the dialogue can never see the user's answer (#440).
        Map<String, Object> fromHistory = extractKeyFieldsFromHistory(workflowName, keyFields);
        extractedFields.putAll(fromHistory);
        saveState(conversationId, workflowName, keyFields, extractedFields);

        Map<String, Object> unExtracted = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : keyFields.entrySet()) {
            if (!extractedFields.containsKey(entry.getKey())) {
                unExtracted.put(entry.getKey(), entry.getValue());
            }
        }
        if (unExtracted.isEmpty()) {
            return new ExtractResult("", extractedFields);
        }
        int askCount = state.get(ASK_COUNT_KEY) instanceof Number number ? number.intValue() : 0;
        if (askCount >= MAX_ASK_ROUNDS) {
            // Python parity (max_response): beyond the bound, extraction gives up — return an
            // empty question so the workflow proceeds instead of looping the user forever.
            return new ExtractResult("", extractedFields);
        }
        state.put(ASK_COUNT_KEY, askCount + 1);
        saveState(conversationId, workflowName, keyFields, extractedFields, state.get(ASK_COUNT_KEY));
        String question = constructQuestion(unExtracted);
        return new ExtractResult(question, extractedFields);
    }

    /**
     * Python {@code extract_key_fields(chat_history, key_fields)} parity — v1 delegates to the
     * LLM with the per-intent chat history; without an LLM nothing is extracted from history.
     *
     * @param workflowName workflow name
     * @param keyFields key field name → description
     * @return extracted fields from history
     * @since 0.1.1
     */
    public Map<String, Object> extractKeyFieldsFromHistory(String workflowName,
            Map<String, Object> keyFields) {
        if (llm == null || keyFields.isEmpty()) {
            return new LinkedHashMap<>();
        }
        List<Map<String, Object>> chatHistory =
                getContextManager().getMessageByIntent(workflowName);
        StringBuilder dialogue = new StringBuilder();
        for (Map<String, Object> unit : chatHistory) {
            dialogue.append(unit.get("role")).append("：")
                    .append(unit.get("content")).append("\n");
        }
        StringBuilder fields = new StringBuilder();
        for (Map.Entry<String, Object> entry : keyFields.entrySet()) {
            fields.append(entry.getKey());
            if (entry.getValue() != null && !String.valueOf(entry.getValue()).isBlank()) {
                fields.append(": ").append(entry.getValue());
            }
            fields.append("\n");
        }
        String output = llm.invoke("你是参数提取助手，从对话中提取指定字段的值。",
                "从以下对话中提取字段：\n" + fields + "\n对话：\n" + dialogue
                        + "\n只输出JSON对象，无法提取的字段不要输出。");
        Map<String, Object> parsed = parseLlmResponse(output);
        parsed.keySet().retainAll(keyFields.keySet());
        return parsed;
    }

    /**
     * Construct a rule-based question listing the un-extracted parameter names/descriptions
     * (Python {@code construct_question_based_on_rule} parity, simplified wording).
     *
     * @param unExtracted un-extracted parameter name → description
     * @return question text
     * @since 0.1.1
     */
    public String constructQuestion(Map<String, Object> unExtracted) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Object> entry : unExtracted.entrySet()) {
            Object description = entry.getValue();
            parts.add(description == null || String.valueOf(description).isBlank()
                    ? entry.getKey() : entry.getKey() + "（" + description + "）");
        }
        return "请问您能否提供以下信息：" + String.join("、", parts) + "？";
    }

    /**
     * Python {@code parse_llm_response} parity ({@code extract_params.py:50-110}): strip
     * markdown fences, rewrite bare JSON keywords to their Python literal spelling, evaluate the
     * literal ({@link PythonLiteralEval} — None/True/False and single quotes normalized), and
     * keep keys with non-None/non-"NONE"/non-empty values. Parse failures yield an empty map
     * (oracle falls back to {}).
     *
     * @param response LLM response
     * @return extracted key fields
     * @since 0.1.1
     */
    public static Map<String, Object> parseLlmResponse(String response) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (response == null || response.isBlank()) {
            return result;
        }
        String cleaned = normalizeJsonKeywords(stripMarkdownFence(response.trim()));
        Object parsed;
        try {
            parsed = PythonLiteralEval.evaluate(cleaned).orElse(null);
        } catch (IllegalArgumentException e) {
            return result; // oracle: literal_eval 与 JSON 回落均失败 → {}
        }
        if (!(parsed instanceof Map<?, ?> map)) {
            return result;
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            Object value = entry.getValue();
            if (isNotNullValue(value)) {
                result.put(String.valueOf(entry.getKey()), value);
            }
        }
        return result;
    }

    private static String stripMarkdownFence(String raw) {
        Matcher matcher = MARKDOWN_FENCE.matcher(raw);
        return matcher.find() ? matcher.group(1).trim() : raw;
    }

    /**
     * Oracle pre-pass ({@code extract_params.py:66-76}): bare {@code null}/{@code true}/{@code
     * false} words are rewritten to {@code None}/{@code True}/{@code False} before evaluation.
     * Unlike the oracle's plain string replacement, quoted strings are matched as opaque tokens
     * so a value that merely spells {@code "null"} is left intact.
     *
     * @param literal literal text
     * @return literal with Python keyword spelling
     */
    private static String normalizeJsonKeywords(String literal) {
        Matcher matcher = JSON_KEYWORD_OR_STRING.matcher(literal);
        StringBuilder normalized = new StringBuilder(literal.length());
        while (matcher.find()) {
            String token = matcher.group();
            String replacement = switch (token) {
                case "true" -> "True";
                case "false" -> "False";
                case "null" -> "None";
                default -> token;
            };
            matcher.appendReplacement(normalized, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(normalized);
        return normalized.toString();
    }

    /**
     * oracle `_is_not_none(v) and str(v)`: 丢 None、"NONE"(忽略大小写)与空串。
     *
     * @param value 待判定的参数值
     * @return {@code true} 表示该值有效(非 null/非 "NONE" 文本/非空串),应保留在参数中
     */
    private static boolean isNotNullValue(Object value) {
        if (value == null) {
            return false;
        }
        String text = String.valueOf(value);
        return !"NONE".equalsIgnoreCase(text) && !text.isEmpty();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadState(String conversationId, String workflowName) {
        Object raw = contextManager.getParamExtractionContext(conversationId, workflowName);
        if (raw instanceof Map<?, ?> map) {
            return new LinkedHashMap<>((Map<String, Object>) map);
        }
        return new LinkedHashMap<>();
    }

    private void saveState(String conversationId, String workflowName,
            Map<String, Object> keyFields, Map<String, Object> extractedFields) {
        saveState(conversationId, workflowName, keyFields, extractedFields, null);
    }

    private void saveState(String conversationId, String workflowName,
            Map<String, Object> keyFields, Map<String, Object> extractedFields, Object askCount) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("key_fields", keyFields);
        state.put("extracted_fields", extractedFields);
        if (askCount != null) {
            state.put(ASK_COUNT_KEY, askCount);
        }
        contextManager.setParamExtractionContext(conversationId, workflowName, state);
    }

    /**
     * Extraction result: the question to ask the user (empty when all fields extracted) and the
     * extracted key fields.
     *
     * @param question question text, empty when nothing to ask
     * @param extractedKeyFields extracted key fields
     * @since 0.1.1
     */
    public record ExtractResult(String question, Map<String, Object> extractedKeyFields) {
        /**
         * Whether all fields were extracted (no question needed).
         *
         * @return true when nothing left to ask
         * @since 0.1.1
         */
        public boolean allExtracted() {
            return question == null || question.isEmpty();
        }
    }

    /**
     * LLM call surface for parameter extraction (host/test injected).
     *
     * @since 0.1.1
     */
    public interface ModelInvoker {
        /**
         * invoke.
         *
         * @param systemPrompt system prompt
         * @param userPrompt user prompt
         * @return LLM output
         * @since 0.1.1
         */
        String invoke(String systemPrompt, String userPrompt);
    }
}

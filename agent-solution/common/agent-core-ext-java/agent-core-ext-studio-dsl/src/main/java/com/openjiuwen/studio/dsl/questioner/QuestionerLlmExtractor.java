/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.questioner;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.component.llm.QuestionerDefaultConfig;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.rails.formatters.DateUtilCompatibleParser;
import com.openjiuwen.studio.dsl.util.StudioModelConfigs;
import com.openjiuwen.studio.dsl.util.StudioSessionModelMaps;
import com.openjiuwen.studio.dsl.util.TypeCoercer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LLM field extraction + reflection for Questioner
 * (Python {@code QuestionerDirectReplyHandler._invoke_llm_for_extraction} / {@code _reflection}).
 *
 * @since 2026-08-26
 */
public final class QuestionerLlmExtractor {
    /** Package-visible for same-package unit tests; always clear after use. */
    static final ThreadLocal<ModelInvoker> TEST_DEFAULT_INVOKER_OVERRIDE = new ThreadLocal<>();

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final Pattern JSON_FENCE =
            Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)\\s*```", Pattern.CASE_INSENSITIVE);
    private static final String REFLECTION_ZH =
            """
            你是一个信息验证助手。请验证以下提取的字段值是否正确。

            字段名称：{{field_name}}
            提取的值：{{response}}

            请仔细检查这个值是否合理、格式是否正确。如果需要修正，请返回修正后的值。
            返回格式：{"{{field_name}}": "修正后的值"} 或 {"{{field_name}}": "原值"} 如果值正确。
            """;
    private static final String REFLECTION_EN = """
            You are an information verification assistant. Please verify if the following
            extracted field value is correct.

            Field name: {{field_name}}
            Extracted value: {{response}}

            Please carefully check if this value is reasonable and if the format is correct.
            If correction is needed, return the corrected value.
            Return format: {"{{field_name}}": "corrected value"} or
            {"{{field_name}}": "original value"} if the value is correct.
            """;

    private final String nodeId;
    private final QuestionerConfig config;
    private ModelInvoker invoker;

    /**
     * QuestionerLlmExtractor.
     *
     * @param nodeId nodeId
     * @param config config
     * @since 0.1.0
     */
    public QuestionerLlmExtractor(String nodeId, QuestionerConfig config) {
        this(nodeId, config, null);
    }

    /**
     * QuestionerLlmExtractor.
     *
     * @param nodeId nodeId
     * @param config config
     * @param invoker invoker
     * @since 0.1.0
     */
    public QuestionerLlmExtractor(String nodeId, QuestionerConfig config, ModelInvoker invoker) {
        this.nodeId = nodeId;
        this.config = config;
        this.invoker = invoker;
    }

    /**
     * hasModelWiring.
     *
     * @param configs configs
     * @return result
     * @since 0.1.0
     */
    public static boolean hasModelWiring(Map<String, Object> configs) {
        if (configs == null) {
            return false;
        }
        if (configs.get("apiKey") != null || configs.get("modelClientConfig") instanceof Map<?, ?>) {
            return true;
        }
        Object model = configs.getOrDefault("modelId", configs.getOrDefault("model", configs.get("modelName")));
        if (model instanceof Map<?, ?> nested) {
            Object name = nested.get("modelName");
            if (name == null) {
                name = nested.get("model");
            }
            return name != null && !String.valueOf(name).isBlank();
        }
        return model != null && !String.valueOf(model).isBlank();
    }

    /**
     * extract.
     *
     * @param query query
     * @param chatHistory chatHistory
     * @param state state
     * @param session session
     * @return result
     * @since 0.1.0
     */
    public Map<String, Object> extract(
            String query, List<Map<String, String>> chatHistory, QuestionerState state, NodeSessionApi session) {
        List<BaseMessage> llmInputs = buildExtractionMessages(query, chatHistory);
        String response;
        try {
            response = ensureInvoker(session).invoke(llmInputs);
        } catch (NullPointerException | ClassCastException
                | IllegalStateException | IllegalArgumentException
                | IndexOutOfBoundsException e) {
            throw new NodeExecutionException(
                    nodeId,
                    "jiuwen.questioner",
                    NodeCauseCode.NODE_INVOKE_FAILED,
                    "failed to invoke llm for extraction: " + e.getMessage(),
                    e);
        }
        traceLlm(session, llmInputs, response);
        Map<String, Object> result = parseJsonObject(response);
        // Python: _try_parse_time_from_user_input before filtering nulls away
        result = tryParseTimeFromUserInput(result, query);
        result = filterValid(result);
        result = reflect(result, state, session);
        return validateAndConvert(result);
    }

    /**
     * Python {@code _try_parse_time_from_user_input} — when LLM left a field null and rails
     * declare {@code date_time_format}, parse the raw user query into that format.
     *
     * @param extracted extracted
     * @param userInput userInput
     * @return result
     * @since 0.1.0
     */
    Map<String, Object> tryParseTimeFromUserInput(Map<String, Object> extracted, String userInput) {
        Map<String, Object> result = extracted == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(extracted);
        if (userInput == null || userInput.isBlank()) {
            return result;
        }
        for (QuestionerField field : config.keyFields()) {
            Object cur = result.get(field.fieldName());
            if (cur != null && isValidValue(cur)) {
                continue;
            }
            String dateFormat = QuestionerRailsHints.dateTimeFormatConstraint(config, field.fieldName());
            if (dateFormat == null || dateFormat.isBlank()) {
                continue;
            }
            java.time.LocalDateTime parsed = DateUtilCompatibleParser.tryParse(userInput.trim()).orElse(null);
            if (parsed != null) {
                result.put(
                        field.fieldName(),
                        DateUtilCompatibleParser.formatWithPyPattern(parsed, dateFormat));
            }
        }
        return result;
    }

    private List<BaseMessage> buildExtractionMessages(String query, List<Map<String, String>> chatHistory) {
        List<BaseMessage> template = QuestionerDefaultConfig.getDefaultTemplate(config.acceptLanguage());
        Map<String, String> keywords = createPromptKeywords(query, chatHistory);
        List<BaseMessage> out = new ArrayList<>();
        for (BaseMessage msg : template) {
            String content = msg.getContent() == null ? "" : String.valueOf(msg.getContent());
            content = replacePlaceholders(content, keywords);
            if (msg instanceof SystemMessage) {
                out.add(new SystemMessage(content));
            } else {
                out.add(new UserMessage(content));
            }
        }
        if (config.promptTemplate() != null && !config.promptTemplate().isBlank()) {
            out.clear();
            out.add(new SystemMessage(replacePlaceholders(config.promptTemplate(), keywords)));
            out.add(new UserMessage(keywords.getOrDefault("dialogue_history", "")));
        }
        return out;
    }

    private Map<String, String> createPromptKeywords(String query, List<Map<String, String>> chatHistory) {
        List<String> requiredNames = new ArrayList<>();
        List<String> paramsList = new ArrayList<>();
        List<String> allConstraints = new ArrayList<>();
        for (QuestionerField f : config.keyFields()) {
            String paramDesc = f.fieldName() + ": " + f.description();
            String constraintStr = QuestionerRailsHints.formatConstraintsForPrompt(config, f.fieldName());
            if (!constraintStr.isBlank()) {
                paramDesc += " " + constraintStr;
                allConstraints.add(f.fieldName() + ": " + constraintStr.strip());
            }
            paramsList.add(paramDesc);
            if (f.required()) {
                requiredNames.add(f.cnFieldName().isBlank() ? f.description() : f.cnFieldName());
            }
        }
        boolean en = "en".equalsIgnoreCase(config.acceptLanguage());
        String requiredName =
                en
                        ? String.join(", ", requiredNames) + " (" + requiredNames.size() + " required field(s))"
                        : String.join("、", requiredNames) + requiredNames.size() + "个必要信息";
        String history = buildHistory(query, chatHistory, en);
        Map<String, String> keywords = new LinkedHashMap<>();
        keywords.put("required_name", requiredName);
        keywords.put("required_params_list", String.join("\n", paramsList));
        String extra = config.extraPromptForFieldsExtraction();
        if (!allConstraints.isEmpty()) {
            String note =
                    en
                            ? "Note: The following fields have constraints - "
                                    + String.join(", ", allConstraints)
                            : "注意：以下字段有约束限制 - " + String.join(", ", allConstraints);
            extra = extra == null || extra.isBlank() ? note : note + "\n" + extra;
        }
        keywords.put("extra_info", extra == null ? "" : extra);
        keywords.put("example", config.exampleContent());
        keywords.put("dialogue_history", history);
        return keywords;
    }

    private String buildHistory(String query, List<Map<String, String>> chatHistory, boolean en) {
        StringBuilder history = new StringBuilder();
        if (chatHistory != null) {
            for (Map<String, String> turn : chatHistory) {
                String role = turn.getOrDefault("role", "user");
                String content = turn.getOrDefault("content", "");
                if (en) {
                    history.append(role).append(": ").append(content).append('\n');
                } else {
                    history.append(role).append("：").append(content).append('\n');
                }
            }
        }
        if (query != null && !query.isBlank() && !historyEndsWithUser(chatHistory, query)) {
            if (en) {
                history.append("user: ").append(query);
            } else {
                history.append("user：").append(query);
            }
        }
        return history.toString();
    }

    private static boolean historyEndsWithUser(List<Map<String, String>> chatHistory, String query) {
        if (chatHistory == null || chatHistory.isEmpty()) {
            return false;
        }
        Map<String, String> last = chatHistory.get(chatHistory.size() - 1);
        return "user".equalsIgnoreCase(last.get("role")) && query.equals(last.get("content"));
    }

    private Map<String, Object> reflect(Map<String, Object> extracted, QuestionerState state, NodeSessionApi session) {
        if (extracted == null || extracted.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> cur = new LinkedHashMap<>(extracted);
        String tmpl = "en".equalsIgnoreCase(config.acceptLanguage()) ? REFLECTION_EN : REFLECTION_ZH;
        for (QuestionerField field : config.keyFields()) {
            Object value = cur.get(field.fieldName());
            if (value == null || "".equals(value) || !field.reflection()) {
                continue;
            }
            Object prev = state.reflectionMap().get(field.fieldName());
            if (prev != null && String.valueOf(prev).equals(String.valueOf(value))) {
                continue;
            }
            try {
                Map<String, String> ph = new LinkedHashMap<>();
                ph.put("field_name", field.fieldName());
                ph.put("response", String.valueOf(Map.of(field.fieldName(), value)));
                String content = replacePlaceholders(tmpl, ph);
                List<BaseMessage> msgs = List.of(new SystemMessage(content));
                String raw = ensureInvoker(session).invoke(msgs);
                Map<String, Object> parsed = parseJsonObject(raw);
                if (parsed.containsKey(field.fieldName())) {
                    Object nv = parsed.get(field.fieldName());
                    cur.put(field.fieldName(), nv);
                    state.reflectionMap().put(field.fieldName(), nv);
                }
            } catch (NullPointerException | ClassCastException
                    | IllegalStateException | IllegalArgumentException
                    | IndexOutOfBoundsException ignored) {
                // Python soft-fails reflection
            }
        }
        return cur;
    }

    private Map<String, Object> validateAndConvert(Map<String, Object> extracted) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (QuestionerField f : config.keyFields()) {
            if (!extracted.containsKey(f.fieldName())) {
                continue;
            }
            Object v = extracted.get(f.fieldName());
            if (!isValidValue(v)) {
                continue;
            }
            out.put(f.fieldName(), TypeCoercer.coerce(v, f.type(), null, false));
        }
        return out;
    }

    /**
     * parseJsonObject.
     *
     * @param response response
     * @return result
     * @since 0.1.0
     */
    public static Map<String, Object> parseJsonObject(String response) {
        if (response == null || response.isBlank()) {
            return Map.of();
        }
        String cleaned = extractJsonFromText(response);
        try {
            Object parsed = MAPPER.readValue(cleaned, Object.class);
            if (parsed instanceof Map<?, ?> m) {
                Map<String, Object> out = new LinkedHashMap<>();
                m.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
        } catch (JsonProcessingException ignored) {
            // fall through to Python-literal (questioner.py ast.literal_eval)
        }
        Map<String, Object> literal = tryPythonLiteralMap(cleaned);
        return literal == null ? Map.of() : literal;
    }

    /**
     * Strict JSON only — Python {@code flow_extractor} path (no literal_eval fallback).
     *
     * @param response response
     * @return map or empty
     */
    public static Map<String, Object> parseJsonObjectStrict(String response) {
        if (response == null || response.isBlank()) {
            return Map.of();
        }
        String cleaned = extractJsonFromText(response);
        try {
            Object parsed = MAPPER.readValue(cleaned, Object.class);
            if (parsed instanceof Map<?, ?> m) {
                Map<String, Object> out = new LinkedHashMap<>();
                m.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
        } catch (JsonProcessingException ignored) {
            return Map.of();
        }
        return Map.of();
    }

    /**
     * tryPythonLiteralMap.
     *
     * @param cleaned cleaned
     * @return result
     * @since 0.1.0
     */
    static Map<String, Object> tryPythonLiteralMap(String cleaned) {
        if (cleaned == null || cleaned.isBlank() || !cleaned.strip().startsWith("{")) {
            return Map.of();
        }
        try {
            String jsonish =
                    cleaned.strip()
                            .replace('\'', '"')
                            .replaceAll("\\bNone\\b", "null")
                            .replaceAll("\\bTrue\\b", "true")
                            .replaceAll("\\bFalse\\b", "false");
            Object parsed = MAPPER.readValue(jsonish, Object.class);
            if (parsed instanceof Map<?, ?> m) {
                Map<String, Object> out = new LinkedHashMap<>();
                m.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
        } catch (JsonProcessingException ignored) {
            // ast.literal_eval parity best-effort
        }
        return Map.of();
    }

    static String extractJsonFromText(String text) {
        String t = text.strip();
        Matcher fence = JSON_FENCE.matcher(t);
        if (fence.find()) {
            return fence.group(1).strip();
        }
        int start = t.indexOf('{');
        int end = t.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return t.substring(start, end + 1);
        }
        return t;
    }

    private static Map<String, Object> filterValid(Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        raw.forEach((k, v) -> {
            if (isValidValue(v)) {
                out.put(k, v);
            }
        });
        return out;
    }

    private static boolean isValidValue(Object v) {
        if (v == null) {
            return false;
        }
        if (v instanceof String s) {
            String t = s.strip().toLowerCase();
            return !t.isEmpty() && !"null".equals(t) && !"none".equals(t);
        }
        if (v instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        if (v instanceof List<?> list) {
            return !list.isEmpty();
        }
        return true;
    }

    private static String replacePlaceholders(String template, Map<String, String> values) {
        String out = template;
        for (Map.Entry<String, String> e : values.entrySet()) {
            out = out.replace("{{" + e.getKey() + "}}", e.getValue() == null ? "" : e.getValue());
        }
        return out;
    }

    private static List<Map<String, Object>> messageMaps(List<BaseMessage> msgs) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (msgs == null) {
            return out;
        }
        for (BaseMessage m : msgs) {
            if (m == null) {
                continue;
            }
            Map<String, Object> turn = new LinkedHashMap<>();
            String role = m.getRole();
            if (role == null || role.isBlank()) {
                String simple = m.getClass().getSimpleName().toLowerCase();
                if (simple.contains("system")) {
                    role = "system";
                } else if (simple.contains("assistant")) {
                    role = "assistant";
                } else {
                    role = "user";
                }
            }
            turn.put("role", role);
            turn.put("content", m.getContent() == null ? "" : String.valueOf(m.getContent()));
            out.add(turn);
        }
        return out;
    }

    private void traceLlm(NodeSessionApi session, List<BaseMessage> inputs, String response) {
        if (session == null || response == null) {
            return;
        }
        Map<String, Object> llmInfo = new LinkedHashMap<>();
        llmInfo.put("llm_inputs", messageMaps(inputs));
        llmInfo.put("llm_outputs", response);
        Map<String, Object> traceData = Map.of("llm_info", llmInfo);
        trace(session, traceData);
        appendRedisTrace(session, traceData);
    }

    private void appendRedisTrace(NodeSessionApi session, Map<String, Object> data) {
        if (session == null || data == null || data.isEmpty()) {
            return;
        }
        try {
            String sessionId = session.getSessionId();
            if (sessionId == null || sessionId.isBlank()) {
                return;
            }
            QuestionerTraceStore.append(sessionId, nodeId, data);
        } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock
        }
    }

    private static void trace(NodeSessionApi session, Map<String, Object> data) {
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

    /**
     * Resolve and cache the model invoker so extract and reflection share one instance.
     * When constructed with a null invoker (no inline apiKey), builds the session
     * {@code model_map} default on first use.
     *
     * @param session node session
     * @return non-null invoker
     */
    private ModelInvoker ensureInvoker(NodeSessionApi session) {
        if (invoker == null) {
            ModelInvoker override = TEST_DEFAULT_INVOKER_OVERRIDE.get();
            invoker = override != null
                    ? override
                    : defaultInvoker(config, StudioSessionModelMaps.resolveModelMap(session));
        }
        return invoker;
    }

    private static ModelInvoker defaultInvoker(QuestionerConfig config, Map<String, Object> modelMap) {
        return messages -> {
            try {
                ModelClientConfig client = resolveClient(config, modelMap);
                ModelRequestConfig request = config.modelRequestConfig();
                if (client == null || request == null) {
                    throw new IllegalStateException("questioner model client/request config missing");
                }
                Model model = new Model(client, request);
                AssistantMessage msg = model.invoke(messages, null, null, null, null, null, null, null, null, null);
                return msg.getContent() == null ? "" : String.valueOf(msg.getContent());
            } catch (NullPointerException | ClassCastException | IllegalStateException
                    | IllegalArgumentException | IndexOutOfBoundsException e) {
                if (e instanceof IllegalStateException ise) {
                    throw ise;
                }
                throw new IllegalStateException(e);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
    }

    /**
     * Prefer inline IR client; otherwise resolve from session model_map.
     *
     * @param config questioner config
     * @param modelMap session model map
     * @return client config
     */
    private static ModelClientConfig resolveClient(QuestionerConfig config, Map<String, Object> modelMap) {
        if (config.modelClientConfig() != null) {
            return config.modelClientConfig();
        }
        Map<String, Object> raw = config.rawConfigs();
        Map<String, Object> src = modelSource(raw);
        String modelName = str(src.getOrDefault("modelName", src.get("model")));
        String modelType = str(src.getOrDefault("modelType", src.get("clientProvider")));
        Map<String, Object> extension = mapOf(src.get("extension"));
        return StudioModelConfigs.resolveClient(
                modelName,
                modelType,
                extension,
                modelMap,
                IllegalStateException::new);
    }

    private static Map<String, Object> modelSource(Map<String, Object> c) {
        Object nested = c.get("modelConfig");
        if (nested instanceof Map<?, ?> m) {
            return castMap(m);
        }
        Object model = c.get("model");
        if (model instanceof Map<?, ?> m) {
            return castMap(m);
        }
        return c;
    }

    private static Map<String, Object> castMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    private static Map<String, Object> mapOf(Object o) {
        if (!(o instanceof Map<?, ?> m)) {
            return Map.of();
        }
        return castMap(m);
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /**
     * Injectable for tests (returns raw LLM text).
     */
    @FunctionalInterface
    public interface ModelInvoker {
        /**
         * invoke.
         *
         * @param messages messages
         * @return result
         * @since 0.1.0
         */
        String invoke(List<BaseMessage> messages);
    }
}

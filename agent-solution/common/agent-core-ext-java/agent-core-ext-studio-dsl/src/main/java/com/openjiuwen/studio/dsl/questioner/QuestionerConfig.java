/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.questioner;

import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.studio.dsl.util.StudioModelConfigs;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Questioner IR config (Python {@code QuestionerConfig}).
 *
 * @since 2026-08-25
 */
public final class QuestionerConfig {
    private final String questionContent;
    private final boolean extractFieldsFromResponse;
    private final String questionConstructionMethod;
    private final int maxResponse;
    private final String acceptLanguage;
    private final String autoAskTemplate;
    private final boolean allowNodeConfirm;
    private final boolean allowNodeBreak;
    private final boolean enumVisible;
    private final List<QuestionerField> keyFields;
    private final Map<String, Object> railsConfig;
    private final Map<String, Object> mockExtractedFields;
    private final String extraPromptForFieldsExtraction;
    private final String exampleContent;
    private final String promptTemplate;
    private final boolean withChatHistory;
    private final ModelClientConfig modelClientConfig;
    private final ModelRequestConfig modelRequestConfig;
    private final Map<String, Object> rawConfigs;

    QuestionerConfig(
            String questionContent,
            boolean extractFieldsFromResponse,
            String questionConstructionMethod,
            int maxResponse,
            String acceptLanguage,
            String autoAskTemplate,
            boolean allowNodeConfirm,
            boolean allowNodeBreak,
            boolean enumVisible,
            List<QuestionerField> keyFields,
            Map<String, Object> railsConfig,
            Map<String, Object> mockExtractedFields,
            String extraPromptForFieldsExtraction,
            String exampleContent,
            String promptTemplate,
            boolean withChatHistory,
            ModelClientConfig modelClientConfig,
            ModelRequestConfig modelRequestConfig,
            Map<String, Object> rawConfigs) {
        this.questionContent = questionContent;
        this.extractFieldsFromResponse = extractFieldsFromResponse;
        this.questionConstructionMethod = questionConstructionMethod;
        this.maxResponse = maxResponse;
        this.acceptLanguage = acceptLanguage;
        this.autoAskTemplate = autoAskTemplate;
        this.allowNodeConfirm = allowNodeConfirm;
        this.allowNodeBreak = allowNodeBreak;
        this.enumVisible = enumVisible;
        this.keyFields = List.copyOf(keyFields);
        this.railsConfig = railsConfig;
        this.mockExtractedFields = mockExtractedFields;
        this.extraPromptForFieldsExtraction =
                extraPromptForFieldsExtraction == null ? "" : extraPromptForFieldsExtraction;
        this.exampleContent = exampleContent == null ? "" : exampleContent;
        this.promptTemplate = promptTemplate == null ? "" : promptTemplate;
        this.withChatHistory = withChatHistory;
        this.modelClientConfig = modelClientConfig;
        this.modelRequestConfig = modelRequestConfig;
        this.rawConfigs = rawConfigs == null ? Map.of() : Map.copyOf(rawConfigs);
    }

    /**
     * fromNodeConfigs.
     *
     * @param configs configs
     * @return result
     * @since 0.1.0
     */

    @SuppressWarnings("unchecked")
    public static QuestionerConfig fromNodeConfigs(Map<String, Object> configs) {
        Map<String, Object> c = configs == null ? Map.of() : configs;
        String questionContent = str(c.getOrDefault("questionContent", c.getOrDefault("question", c.get("prompt"))));
        boolean extract = bool(c.get("extractFieldsFromResponse"), true);
        String method = str(c.getOrDefault("questionConstructionMethod", "rule_based"));
        if (method.isBlank()) {
            method = "rule_based";
        }
        int maxResponse = 3;
        Object mr = c.get("maxResponse");
        if (mr instanceof Number n) {
            maxResponse = n.intValue();
        }
        String lang = str(c.getOrDefault("acceptLanguage", "zh"));
        String template = str(c.get("autoAskTemplate"));
        boolean allowConfirm = bool(c.get("allowNodeConfirm"), false);
        boolean allowBreak = bool(c.get("allowNodeBreak"), false);
        boolean enumVisible = bool(c.get("enumVisible"), false);
        List<QuestionerField> fields = parseFields(c);
        Map<String, Object> rails = mapOf(c.get("railsConfig"));
        Map<String, Object> mock = mapOf(c.get("mockExtractedFields"));
        String extra = str(c.getOrDefault("extraPromptForFieldsExtraction",
                c.get("extra_prompt_for_fields_extraction")));
        String example = str(c.getOrDefault("exampleContent", c.get("example_content")));
        String promptTpl = str(c.getOrDefault("promptTemplate", c.get("prompt_template")));
        boolean withChat = bool(c.getOrDefault("withChatHistory", c.get("with_chat_history")), false);

        ModelWiring wiring = resolveModelWiring(c);

        return new QuestionerConfig(
                questionContent,
                extract,
                method,
                maxResponse,
                lang,
                template,
                allowConfirm,
                allowBreak,
                enumVisible,
                fields,
                rails,
                mock,
                extra,
                example,
                promptTpl,
                withChat,
                wiring.clientCfg(),
                wiring.reqCfg(),
                wiring.raw());
    }

    private record ModelWiring(ModelClientConfig clientCfg, ModelRequestConfig reqCfg, Map<String, Object> raw) {}

    private static ModelWiring resolveModelWiring(Map<String, Object> c) {
        ModelClientConfig clientCfg = null;
        ModelRequestConfig reqCfg = null;
        if (QuestionerLlmExtractor.hasModelWiring(c)) {
            reqCfg = buildRequest(c);
            clientCfg = tryBuildInlineClient(c).orElse(null);
        }
        Map<String, Object> raw = new LinkedHashMap<>();
        c.forEach((k, v) -> {
            if (v != null) {
                raw.put(String.valueOf(k), v);
            }
        });
        return new ModelWiring(clientCfg, reqCfg, raw);
    }

    /**
     * Build client only when IR already embeds credentials; otherwise empty for
     * session {@code model_map} resolution at invoke time.
     *
     * @param c node configs
     * @return inline client config when apiKey present
     */
    private static Optional<ModelClientConfig> tryBuildInlineClient(Map<String, Object> c) {
        Object nested = c.get("modelClientConfig");
        Map<String, Object> src = nested instanceof Map<?, ?> m ? cast(m) : c;
        Object apiKeyObj = src.get("apiKey");
        if (apiKeyObj == null) {
            apiKeyObj = src.get("api_key");
        }
        if (apiKeyObj == null || String.valueOf(apiKeyObj).isBlank()) {
            return Optional.empty();
        }
        return Optional.of(buildClient(c));
    }

    private static ModelClientConfig buildClient(Map<String, Object> c) {
        Object nested = c.get("modelClientConfig");
        ModelClientConfig.Builder b = ModelClientConfig.builder();
        Map<String, Object> src = nested instanceof Map<?, ?> m ? cast(m) : c;
        if (src.get("apiKey") != null) {
            b.apiKey(String.valueOf(src.get("apiKey")));
        }
        Object base = src.getOrDefault("apiBase", src.get("baseUrl"));
        if (base != null) {
            b.apiBase(String.valueOf(base));
        }
        Object provider = src.getOrDefault("clientProvider", src.get("provider"));
        b.clientProvider(provider == null ? "OpenAI" : String.valueOf(provider));
        // Only set clientId when IR explicitly provides it (Python UUID default otherwise)
        Object clientId = src.get("clientId");
        if (clientId == null) {
            clientId = src.get("client_id");
        }
        if (clientId != null && !String.valueOf(clientId).isBlank()) {
            b.clientId(String.valueOf(clientId));
        }
        Object verifySsl = src.getOrDefault("verifySsl", src.get("verify_ssl"));
        if (verifySsl != null) {
            b.verifySsl(!Boolean.FALSE.equals(verifySsl) && !"false".equalsIgnoreCase(String.valueOf(verifySsl)));
        }
        Object customHeaders = src.get("custom_headers");
        if (customHeaders instanceof Map<?, ?> headers) {
            java.util.Map<String, Object> collected = new java.util.LinkedHashMap<>();
            headers.forEach((k, v) -> {
                if (k != null && v != null && !String.valueOf(v).isBlank()) {
                    collected.put(String.valueOf(k), String.valueOf(v));
                }
            });
            b.customHeaders(collected);
        }
        return b.build();
    }

    private static ModelRequestConfig buildRequest(Map<String, Object> c) {
        Map<String, Object> src = modelSource(c);
        Object hyperRaw = src.getOrDefault("hyperParameters", src.get("hyper_parameters"));
        Map<String, Object> hyper = hyperRaw instanceof Map<?, ?> hm ? cast(hm) : src;
        Object name = src.getOrDefault("modelName", src.get("model"));
        return StudioModelConfigs.buildRequest(
                name == null ? "" : String.valueOf(name),
                hyper,
                StudioModelConfigs.PROVIDER_DEFAULT_TEMPERATURE,
                StudioModelConfigs.PROVIDER_DEFAULT_TOP_P);
    }

    /**
     * Prefer nested {@code modelConfig} / {@code model} object when present.
     *
     * @param c node configs
     * @return model field source map
     */
    private static Map<String, Object> modelSource(Map<String, Object> c) {
        Object nested = c.get("modelConfig");
        if (nested instanceof Map<?, ?> m) {
            return cast(m);
        }
        Object model = c.get("model");
        if (model instanceof Map<?, ?> m) {
            return cast(m);
        }
        return c;
    }

    private static Map<String, Object> cast(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<QuestionerField> parseFields(Map<String, Object> c) {
        Object raw = c.get("fieldNames");
        if (raw == null) {
            raw = c.get("keyFields");
        }
        if (raw == null) {
            Object uf = c.get("userFields");
            if (uf instanceof Map<?, ?> m) {
                raw = m.get("inputs");
            }
        }
        List<QuestionerField> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, Object> cast = new LinkedHashMap<>();
                    m.forEach((k, v) -> cast.put(String.valueOf(k), v));
                    out.add(QuestionerField.fromMap(cast));
                } else if (item instanceof String s) {
                    out.add(new QuestionerField(s, "", "string", s, false, null, false));
                } else {
                    String.valueOf(Boolean.FALSE);
                }
            }
        }
        return out;
    }

    private static Map<String, Object> mapOf(Object o) {
        if (!(o instanceof Map<?, ?> m)) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
    private static boolean bool(Object o, boolean def) {
        if (o instanceof Boolean b) {
        return b;
    }
        if (o == null) {
            return def;
        }
        return Boolean.parseBoolean(String.valueOf(o));
    }

    /**
     * questionContent.
     *
     * @return result
     * @since 0.1.0
     */
    public String questionContent() {
        return questionContent;
    }

    /**
     * extractFieldsFromResponse.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean extractFieldsFromResponse() {
        return extractFieldsFromResponse;
    }

    /**
     * questionConstructionMethod.
     *
     * @return result
     * @since 0.1.0
     */
    public String questionConstructionMethod() {
        return questionConstructionMethod;
    }

    /**
     * maxResponse.
     *
     * @return result
     * @since 0.1.0
     */
    public int maxResponse() {
        return maxResponse;
    }

    /**
     * acceptLanguage.
     *
     * @return result
     * @since 0.1.0
     */
    public String acceptLanguage() {
        return acceptLanguage;
    }

    /**
     * autoAskTemplate.
     *
     * @return result
     * @since 0.1.0
     */
    public String autoAskTemplate() {
        return autoAskTemplate;
    }

    /**
     * allowNodeConfirm.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean allowNodeConfirm() {
        return allowNodeConfirm;
    }

    /**
     * allowNodeBreak.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean allowNodeBreak() {
        return allowNodeBreak;
    }

    /**
     * enumVisible.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean enumVisible() {
        return enumVisible;
    }

    /**
     * keyFields.
     *
     * @return result
     * @since 0.1.0
     */
    public List<QuestionerField> keyFields() {
        return keyFields;
    }
    public Map<String, Object> railsConfig() {
        return railsConfig;
    }

    public Map<String, Object> mockExtractedFields() {
        return mockExtractedFields;
    }

    /**
     * extraPromptForFieldsExtraction.
     *
     * @return result
     * @since 0.1.0
     */
    public String extraPromptForFieldsExtraction() {
        return extraPromptForFieldsExtraction;
    }

    /**
     * exampleContent.
     *
     * @return result
     * @since 0.1.0
     */
    public String exampleContent() {
        return exampleContent;
    }

    /**
     * promptTemplate.
     *
     * @return result
     * @since 0.1.0
     */
    public String promptTemplate() {
        return promptTemplate;
    }

    /**
     * withChatHistory.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean withChatHistory() {
        return withChatHistory;
    }

    /**
     * modelClientConfig.
     *
     * @return result
     * @since 0.1.0
     */
    public ModelClientConfig modelClientConfig() {
        return modelClientConfig;
    }

    /**
     * modelRequestConfig.
     *
     * @return result
     * @since 0.1.0
     */
    public ModelRequestConfig modelRequestConfig() {
        return modelRequestConfig;
    }
    public Map<String, Object> rawConfigs() {
        return rawConfigs;
    }

    /**
     * hasModelWiring.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean hasModelWiring() {
        return modelRequestConfig != null;
    }

    /**
     * hasQuestionContent.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean hasQuestionContent() {
        return questionContent != null && !questionContent.isBlank();
    }

    /**
     * needExtractFields.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean needExtractFields() {
        return extractFieldsFromResponse && !keyFields.isEmpty();
    }

    /**
     * Python {@code _need_extract_fields} — still extracting when configured fields exceed extracted count.
     *
     * @param state state
     * @return true when more extraction rounds are needed
     */
    public boolean needExtractFields(QuestionerState state) {
        if (!extractFieldsFromResponse || keyFields.isEmpty()) {
        return false;
    }
        // Python counts state.extracted_key_fields, which only ever holds truthy
        // values (questioner.py:1403-1406); null-valued keys (legacy/injected
        // states) must not count as extracted (#406 M16).
        int extracted = 0;
        if (state != null) {
            for (Object v : state.extractedFields().values()) {
                if (QuestionerState.truthyValue(v)) {
                    extracted++;
                }
            }
        }
        return keyFields.size() > extracted;
    }
}

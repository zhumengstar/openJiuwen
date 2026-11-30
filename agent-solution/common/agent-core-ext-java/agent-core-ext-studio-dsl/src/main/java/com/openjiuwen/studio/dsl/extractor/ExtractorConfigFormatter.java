/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.extractor;

import com.openjiuwen.studio.dsl.util.StudioModelConfigs;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Preprocesses Extractor IR configs (Python {@code format_extractor_configs}).
 *
 * @since 2026-08-26
 */
final class ExtractorConfigFormatter {
    private static final String DEFAULT_EXAMPLE =
            """
            用户输入: 我是小明，性别是男
            指定参数：[name:姓名, age:年龄, gender:性别]
            提取结果：{"name":"小明","age":null,"gender":"男"}
            """;

    private ExtractorConfigFormatter() {}

    @SuppressWarnings("unchecked")
    static ExtractorConfig format(Map<String, Object> configs) {
        Map<String, Object> c = camelKeysToSnake(configs);
        ModelSetup model = resolveModelSetup(c);

        String questionContent = str(c.getOrDefault("question_content", c.get("question")));
        String extra = str(c.get("extra_prompt_for_fields_extraction"));

        Map<String, String> cnFields = new LinkedHashMap<>();
        List<Map<String, Object>> keyFields = new ArrayList<>();
        collectKeyFields(c, cnFields, keyFields);

        boolean withChat = bool(c.get("with_chat_history"), false) || bool(c.get("withChatHistory"), false);
        // Oracle format_extractor_configs: only copy rounds when with_chat_history; missing → None;
        // non-int kept as-is and fails later in get_latest_k_rounds_chat (not at format time).
        Optional<Object> roundsOpt =
                resolveChatHistoryMaxRounds(withChat, c.get("chat_history_max_rounds"));
        Object maxRounds = roundsOpt.isPresent() ? roundsOpt.get() : null;

        List<Map<String, String>> promptTpl = collectPromptTemplate(c);

        String example = str(c.getOrDefault("example_content", c.get("exampleContent")));
        if (example.isBlank()) {
            example = DEFAULT_EXAMPLE;
        }

        Boolean inputComplement = nullableBool(c.get("input_complement"));
        Boolean extractFieldsFromResponse = nullableBool(c.get("extract_fields_from_response"));

        return new ExtractorConfig(
                model.name(),
                model.type(),
                withChat,
                maxRounds,
                extra,
                questionContent,
                cnFields,
                keyFields,
                model.hyper(),
                model.extension(),
                promptTpl,
                example,
                inputComplement,
                extractFieldsFromResponse,
                configs);
    }

    private record ModelSetup(
            String name, String type, Map<String, Object> hyper, Map<String, Object> extension) {}

    private static ModelSetup resolveModelSetup(Map<String, Object> c) {
        Map<String, Object> model = mapOf(c.get("model"));
        String modelName = str(first(model, "model_name", "modelName", "name"));
        if (modelName.isBlank() && c.get("model") != null && !(c.get("model") instanceof Map<?, ?>)) {
            modelName = String.valueOf(c.get("model"));
        }
        String modelType = str(first(model, "model_type", "modelType", "type"));
        Map<String, Object> hyper = new LinkedHashMap<>();
        Object hyperRaw = firstObj(model, "hyper_parameters", "hyperParameters");
        if (hyperRaw instanceof Map<?, ?> hm) {
            hm.forEach((k, v) -> hyper.put(String.valueOf(k), v));
        }
        double topP = doubleOf(hyper.get("top_p"), StudioModelConfigs.EXTRACTOR_DEFAULT_TOP_P);
        double temp = doubleOf(hyper.get("temperature"), StudioModelConfigs.EXTRACTOR_DEFAULT_TEMPERATURE);
        hyper.putIfAbsent("top_p", topP);
        hyper.putIfAbsent("temperature", temp);
        Map<String, Object> extension = mapOf(model.get("extension"));
        return new ModelSetup(modelName, modelType, hyper, extension);
    }

    private static void collectKeyFields(
            Map<String, Object> c, Map<String, String> cnFields, List<Map<String, Object>> keyFields) {
        Object fieldNames = c.get("field_names");
        if (fieldNames == null) {
            fieldNames = c.get("fieldNames");
        }
        if (fieldNames instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> m)) {
                    continue;
                }
                String fname = str(first(m, "field_name", "fieldName", "name"));
                String cn = str(first(m, "cn_field_name", "cnFieldName", fname));
                String desc = str(first(m, "description", "desc"));
                if (!fname.isBlank()) {
                    cnFields.put(fname, cn.isBlank() ? fname : cn);
                    Map<String, Object> kf = new LinkedHashMap<>();
                    kf.put("name", fname);
                    kf.put("desc", desc);
                    kf.put("default_value", m.get("default_value"));
                    keyFields.add(kf);
                }
            }
        } else if (c.get("extraConfig") instanceof List<?> legacy) {
            for (Object item : legacy) {
                if (!(item instanceof Map<?, ?> m)) {
                    continue;
                }
                String name = str(m.get("name"));
                String cn = str(m.get("questionKeyWord"));
                String desc = str(m.get("description"));
                if (!name.isBlank()) {
                    cnFields.put(name, cn.isBlank() ? name : cn);
                    keyFields.add(Map.of("name", name, "desc", desc));
                }
            }
        } else {
            String.valueOf(Boolean.FALSE);
        }
    }

    private static List<Map<String, String>> collectPromptTemplate(Map<String, Object> c) {
        List<Map<String, String>> promptTpl = new ArrayList<>();
        Object pt = c.getOrDefault("prompt_template", c.get("promptTemplate"));
        if (pt instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, String> turn = new LinkedHashMap<>();
                    turn.put("role", str(m.get("role")));
                    turn.put("content", str(m.get("content")));
                    promptTpl.add(turn);
                }
            }
        }
        return promptTpl;
    }

    private static Map<String, Object> camelKeysToSnake(Map<String, Object> input) {
        Map<String, Object> out = new LinkedHashMap<>();
        input.forEach((k, v) -> out.put(camelToSnake(k), v));
        return out;
    }

    private static String camelToSnake(String text) {
        if (text == null || text.isEmpty()) {
        return "";
    }
        StringBuilder sb = new StringBuilder();
        sb.append(Character.toLowerCase(text.charAt(0)));
        for (int i = 1; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isUpperCase(ch)) {
                sb.append('_').append(Character.toLowerCase(ch));
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static Map<String, Object> mapOf(Object o) {
        if (!(o instanceof Map<?, ?> m)) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
    private static String first(Map<?, ?> m, String... keys) {
        for (String k : keys) {
            Object v = m.get(k);
            if (v != null && !String.valueOf(v).isBlank()) {
                return String.valueOf(v);
            }
        }
        return "";
    }

    private static Object firstObj(Map<?, ?> m, String... keys) {
        return firstObjOpt(m, keys).orElse(null);
    }

    private static Optional<Object> firstObjOpt(Map<?, ?> m, String... keys) {
        for (String k : keys) {
            Object v = m.get(k);
            if (v != null) {
                return Optional.ofNullable(v);
            }
        }
        return Optional.empty();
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

    private static Boolean nullableBool(Object o) {
        if (o instanceof Boolean b) {
        return b;
    }
        return Boolean.FALSE;
    }

    private static int intOf(Object o, int def) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        if (o == null) {
            return def;
        }
        try {
            return Integer.parseInt(String.valueOf(o));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /**
     * Python {@code format_extractor_configs} chat_history_max_rounds handling.
     *
     * <p>When {@code withChat} is false the key is not copied (dataclass default 0). When true,
     * missing → empty Optional (None / all history); Number or int-like String → int; other values
     * kept verbatim (oracle defers failure to history trim).
     *
     * @param withChat whether {@code with_chat_history} is enabled
     * @param raw IR value of {@code chat_history_max_rounds}, may be null
     * @return empty when rounds are None; otherwise the resolved int or raw non-int
     */
    private static Optional<Object> resolveChatHistoryMaxRounds(boolean withChat, Object raw) {
        if (!withChat) {
            return Optional.of(0);
        }
        if (raw == null) {
            return Optional.empty();
        }
        if (raw instanceof Number n) {
            return Optional.of(n.intValue());
        }
        String text = String.valueOf(raw).trim();
        try {
            return Optional.of(Integer.parseInt(text));
        } catch (NumberFormatException e) {
            return Optional.of(raw);
        }
    }

    private static double doubleOf(Object o, double def) {
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        if (o instanceof Boolean b) {
            return b ? 1.0 : 0.0;
        }
        if (o == null) {
            return def;
        }
        try {
            return Double.parseDouble(String.valueOf(o));
        } catch (NumberFormatException e) {
            return def;
        }
    }
}

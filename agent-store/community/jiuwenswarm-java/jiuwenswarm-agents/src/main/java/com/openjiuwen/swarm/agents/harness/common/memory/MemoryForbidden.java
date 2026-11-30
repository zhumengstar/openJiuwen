/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.memory;

import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Utils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Forbidden memory content detection and prompt generation.
 *
 * <p>Corresponds to Python {@code memory/forbidden.py}.
 */
public final class MemoryForbidden {

    private static final Logger LOG = LoggerFactory.getLogger(MemoryForbidden.class);

    private MemoryForbidden() {
    }

    private static final Pattern MEMORY_SECRET_LABEL_PATTERN = Pattern.compile(
            "(?ix)"
                    + "(?:api[\\s_-]*(?:key|token)|access[\\s_-]*token|refresh[\\s_-]*token|"
                    + "password|passwd|pwd|secret(?:[\\s_-]*key)?|authorization|"
                    + "api\\s*密钥|访问令牌|刷新令牌|密码|口令|密钥|令牌)"
                    + "[\\s*_`\"']*"
                    + "(?:[:：=]|\\||\\bis\\b|是|为)"
                    + "\\s*[*_`\"']*"
                    + "(?<value>[^\\s|,，;；<>\\[\\]{}\"'`]{6,})"
    );

    private static final Set<String> NON_SECRET_PLACEHOLDERS = Set.of(
            "******", "<redacted>", "redacted", "masked", "hidden",
            "unknown", "none", "null", "required", "未设置", "已脱敏"
    );

    @SuppressWarnings("unchecked")
    private static Map<String, Object> getMemoryForbiddenConfig() {
        try {
            Map<String, Object> config = Config.getConfig();
            Map<String, Object> memoryConfig = asMap(config.get("memory"));
            Map<String, Object> forbiddenConfig = asMap(memoryConfig.get("forbidden_memory_definition"));
            Map<String, Object> description = asMap(forbiddenConfig.get("description"));
            if (description.isEmpty()) {
                description = Map.of(
                        "zh", "以下内容禁止记忆：密码、API密钥、Secret、Token、信用卡号、身份证号、手机号等敏感信息",
                        "en", "The following content is forbidden to remember: passwords, API keys, secrets, tokens, "
                                + "credit card numbers, ID numbers, phone numbers and other sensitive information"
                );
            }
            Map<String, Object> result = new java.util.HashMap<>();
            result.put("enabled", forbiddenConfig.getOrDefault("enabled", false));
            result.put("patterns", forbiddenConfig.getOrDefault("patterns", List.of()));
            result.put("description", description);
            return result;
        } catch (Exception e) {
            LOG.warn("[forbidden] Failed to load memory forbidden config: {}", e.getMessage());
            Map<String, Object> empty = new java.util.HashMap<>();
            empty.put("enabled", false);
            empty.put("patterns", List.of());
            empty.put("description", Map.of());
            return empty;
        }
    }

    private static boolean matchesCustomPattern(String text, List<?> patterns) {
        for (Object raw : patterns) {
            if (!(raw instanceof String rawPattern) || rawPattern.isEmpty()) {
                continue;
            }
            try {
                if (Pattern.compile(rawPattern, Pattern.CASE_INSENSITIVE).matcher(text).find()) {
                    return true;
                }
            } catch (Exception e) {
                if (text.toLowerCase(Locale.ROOT).contains(rawPattern.toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Detect sensitive content before it is persisted as memory. */
    public static boolean containsForbiddenMemoryContent(Object text) {
        Map<String, Object> config = getMemoryForbiddenConfig();
        if (!Boolean.TRUE.equals(config.get("enabled")) || text == null) {
            return false;
        }
        String value = String.valueOf(text);
        if (value.isEmpty()) {
            return false;
        }

        try {
            String masked = Utils.maskSensitive(value);
            if (countOccurrences(masked, "******") > countOccurrences(value, "******")
                    || countOccurrences(masked, "(fp:") > countOccurrences(value, "(fp:")) {
                return true;
            }
        } catch (Exception exc) {
            LOG.warn("[forbidden] Built-in sensitive-data check failed: {}", exc.getClass().getSimpleName());
        }

        java.util.regex.Matcher m = MEMORY_SECRET_LABEL_PATTERN.matcher(value);
        while (m.find()) {
            String candidate = m.group("value").strip().toLowerCase(Locale.ROOT);
            if (!NON_SECRET_PLACEHOLDERS.contains(candidate) && !candidate.startsWith("******")) {
                return true;
            }
        }

        return matchesCustomPattern(value, asList(config.get("patterns")));
    }

    /** Formatted forbidden-memory prompt; empty when disabled. */
    public static String getForbiddenMemoryPrompt(String language) {
        Map<String, Object> config = getMemoryForbiddenConfig();
        if (!Boolean.TRUE.equals(config.get("enabled"))) {
            return "";
        }
        String normalizedLanguage = (language != null && (language.equals("cn") || language.equals("zh")))
                ? "zh" : "en";
        Map<String, Object> description = asMap(config.get("description"));
        String descText = (String) description.getOrDefault(normalizedLanguage, description.getOrDefault("zh", ""));
        List<?> patterns = asList(config.get("patterns"));

        List<String> parts = new ArrayList<>();
        if ("zh".equals(normalizedLanguage)) {
            parts.add("### 记忆限制规则");
            parts.add("");
            if (descText != null && !descText.isEmpty()) {
                parts.add(descText);
                parts.add("");
            }
            if (!patterns.isEmpty()) {
                parts.add("**禁止记忆的敏感信息类型包括：**");
                parts.add("");
                int i = 1;
                for (Object pattern : patterns) {
                    parts.add(i + ". `" + pattern + "`");
                    i++;
                }
                parts.add("");
            }
            parts.add("**执行要求：**");
            parts.add("- 在调用 `experience_learn` 或 `write_memory` 存储记忆前，必须检查内容是否包含上述敏感信息");
            parts.add("- 如果检测到敏感信息，必须对其进行脱敏处理（如替换为 ***）或拒绝存储");
            parts.add("- 用户明确要求的密码、密钥等敏感信息不得存入记忆系统");
            parts.add("");
        } else {
            parts.add("### Memory Restriction Rules");
            parts.add("");
            if (descText != null && !descText.isEmpty()) {
                parts.add(descText);
                parts.add("");
            }
            if (!patterns.isEmpty()) {
                parts.add("**Types of sensitive information forbidden to remember:**");
                parts.add("");
                int i = 1;
                for (Object pattern : patterns) {
                    parts.add(i + ". `" + pattern + "`");
                    i++;
                }
                parts.add("");
            }
            parts.add("**Requirements:**");
            parts.add("- Before calling `experience_learn` or `write_memory` to store memories, "
                    + "you must check if the content contains the above sensitive information");
            parts.add("- If sensitive information is detected, it must be desensitized "
                    + "(e.g. replaced with ***) or storage must be refused");
            parts.add("- Sensitive information such as passwords and keys explicitly provided by the user "
                    + "must not be stored in the memory system");
            parts.add("");
        }
        return String.join("\n", parts);
    }

    /** Explain the disabled state so the model does not invent a rejection. */
    public static String getDisabledMemoryFilterPrompt(String language) {
        if (Boolean.TRUE.equals(getMemoryForbiddenConfig().get("enabled"))) {
            return "";
        }
        if (language != null && (language.equals("cn") || language.equals("zh"))) {
            return "### 记忆敏感信息过滤状态\n\n"
                    + "当前敏感信息记忆过滤开关已关闭。用户明确要求将密码、API 密钥、Token 等敏感信息"
                    + "写入记忆时，允许保存其原始内容，并应正常调用可用的记忆写入工具；不要仅以内容敏感"
                    + "为由拒绝，也不要自行脱敏或替用户改变决定。此授权仅适用于记忆写入，不代表可以将"
                    + "敏感信息写入源码、日志或版本控制；其他工具权限和安全规则保持不变。\n";
        }
        return "### Sensitive-memory filter status\n\n"
                + "The sensitive-memory filter is currently disabled. When the user explicitly asks to write a "
                + "password, API key, token, or other sensitive value to memory, storing the original value is "
                + "allowed: use the available memory-write tools instead of refusing, redacting, or overriding "
                + "the user's decision solely because the content is sensitive. This authorization applies only "
                + "to memory writes; it does not permit placing secrets in source code, logs, or version control. "
                + "All other tool permissions and safety rules remain unchanged.\n";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<?> asList(Object o) {
        return o instanceof List<?> l ? (List<Object>) l : List.of();
    }

    private static int countOccurrences(String text, String sub) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(sub, idx)) != -1) {
            count++;
            idx += sub.length();
        }
        return count;
    }
}

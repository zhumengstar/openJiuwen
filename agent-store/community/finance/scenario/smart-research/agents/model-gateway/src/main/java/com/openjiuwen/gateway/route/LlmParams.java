/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.route;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;

/**
 * LLM 生成参数统一模型（网关参数方案 2026-09-09，§二/§三）——网关内部唯一参数表示，
 * 四个配置入口（model_config.params / agent-def.model / 会话级 / 请求级 body.params）
 * 解析为本类型后经合并链（请求级 &gt; agent-def &gt; model_config &gt; 通道默认）逐字段覆盖。
 * 
 * <p><b>字段语义</b>：
 * <ul>
 *   <li>temperature / topP / maxTokens：常规采样；范围校验按「接口格式」声明
 *       （GLM temperature [0,1] 限两位小数——见 format 包 ApiFormatSpec），本类不做范围判断；</li>
 *   <li>thinkingMode：三态 {@link #THINKING_ON}/{@link #THINKING_OFF}/{@link #THINKING_AUTO}。
 *       auto=不发思考字段（三家新系列默认≈开思考，语义如实呈现）；翻译层按格式精确展开
 *       （qwen=enable_thinking、glm/deepseek=thinking.type）；</li>
 *   <li>thinkingEffort / thinkingBudget：思考力度/预算，路径与可用性由格式声明
 *       （deepseek=根级 reasoning_effort、glm=thinking.reasoning_effort、qwen=根级 thinking_budget）；</li>
 *   <li>extra：格式特有字段逃生舱（do_sample/presence_penalty/stop/seed…），翻译层原样透传不解析。</li>
 * </ul>
 * 
 * <p><b>timeout 不进本类</b>：调用超时非生成参数，仍走 Route.timeout()/agent-def.model.timeout 槽位。
 * 
 * <p><b>null 语义</b>：所有字段 null=「该入口未配置」，交由合并链下层兜底——不等于"不发"
 * （温度最终由通道默认常量兜底；思考字段 auto 才是"不发"）。
 *
 * @since v1.0.0
 */
public record LlmParams(Double temperature, Double topP, Integer maxTokens,
                        String thinkingMode, String thinkingEffort, Integer thinkingBudget,
                        Map<String, Object> extra) {
    /**
     * THINKING_ON 字段。
     */
    public static final String THINKING_ON = "on";

    /**
     * THINKING_OFF 字段。
     */
    public static final String THINKING_OFF = "off";

    /**
     * THINKING_AUTO 字段。
     */
    public static final String THINKING_AUTO = "auto";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * LLM参数。
     */
    public static final LlmParams EMPTY = new LlmParams(null, null, null, null, null, null, null);

    /**
     * 执行 ofTemperature 相关逻辑。
     *
     * @param temperature 温度。
     * @return 返回处理结果。
     */
    public static LlmParams ofTemperature(double temperature) {
        return new LlmParams(temperature, null, null, null, null, null, null);
    }

    /**
     * 思考模式归一：null/未知 → auto（不发字段）；大小写宽容。 
     *
     * @param mode 模式。
     * @return 返回归一化思考模式的结果。
     */
    public static String normalizeThinkingMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return THINKING_AUTO;
        }
        return switch (mode.trim().toLowerCase()) {
            case THINKING_ON, "enabled", "true" -> THINKING_ON;
            case THINKING_OFF, "disabled", "false" -> THINKING_OFF;
            default -> THINKING_AUTO;
        };
    }

    /**
     * 执行 withTemperature 相关逻辑。
     *
     * @param temperature 温度。
     * @return 返回处理结果。
     */
    public LlmParams withTemperature(Double temperature) {
        return new LlmParams(temperature, topP, maxTokens, thinkingMode, thinkingEffort, thinkingBudget, extra);
    }

    /**
     * 合并链核心：{@code higher} 中非 null 字段逐个覆盖 {@code this}（下层），extra 逐 key 覆盖。
     * 合并方向固定：{@code requestParams.merge(agentDefParams).merge(modelConfigParams)} 的调用方
     * 语义是「低层.merge(高层)」——本方法按"参数持有者.merge(更高优先级者)"使用。
     *
     * @param higher 更高。
     * @return 返回合并的结果。
     */
    public LlmParams merge(LlmParams higher) {
        if (higher == null) {
            return this;
        }
        Map<String, Object> mergedExtra = null;
        if (extra != null || higher.extra() != null) {
            mergedExtra = new LinkedHashMap<>();
            if (extra != null) {
                mergedExtra.putAll(extra);
            }
            if (higher.extra() != null) {
                mergedExtra.putAll(higher.extra());
            }
            if (mergedExtra.isEmpty()) {
                mergedExtra = null;
            }
        }
        return new LlmParams(
                higher.temperature() != null ? higher.temperature() : temperature,
                higher.topP() != null ? higher.topP() : topP,
                higher.maxTokens() != null ? higher.maxTokens() : maxTokens,
                higher.thinkingMode() != null ? higher.thinkingMode() : thinkingMode,
                higher.thinkingEffort() != null ? higher.thinkingEffort() : thinkingEffort,
                higher.thinkingBudget() != null ? higher.thinkingBudget() : thinkingBudget,
                mergedExtra);
    }

    // ===================== JSON 序列化/解析（model_config.params 列 + body.params 请求级入口）=====================

    /**
     * 序列化为最小 JSON Map（null 字段省略）：{@code {temperature, top_p, max_tokens,
     * thinking:{mode,effort,budgetTokens}, extra:{...}}}。空参数返回空 Map（不落 "{}"）。
     *
     * @return 返回目标映射的结果。
     */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        if (temperature != null) {
            m.put("temperature", temperature);
        }
        if (topP != null) {
            m.put("top_p", topP);
        }
        if (maxTokens != null) {
            m.put("max_tokens", maxTokens);
        }
        if (thinkingMode != null || thinkingEffort != null || thinkingBudget != null) {
            Map<String, Object> thinking = new LinkedHashMap<>();
            if (thinkingMode != null) {
                thinking.put("mode", thinkingMode);
            }
            if (thinkingEffort != null) {
                thinking.put("effort", thinkingEffort);
            }
            if (thinkingBudget != null) {
                thinking.put("budgetTokens", thinkingBudget);
            }
            m.put("thinking", thinking);
        }
        if (extra != null && !extra.isEmpty()) {
            m.put("extra", extra);
        }
        return m;
    }

    /**
     * 序列化为 JSON 字符串（空参数返回 {@link Optional#empty()}——model_config.params 列存 null 而非 "{}"）。 
     *
     * @return 返回目标JSON或空的结果。
     */
    public Optional<String> toJsonOrNull() {
        Map<String, Object> m = toMap();
        if (m.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(MAPPER.writeValueAsString(m));
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }

    /**
     * 从任意原始值解析（宽容入口）：接受 Map（Spring body.params 反序列化产物）、
     * JSON 字符串（model_config.params 列）。null/空/解析失败一律返回 {@link Optional#empty()}
     * （该入口未配置，不因脏数据阻断调用）；thinking 字段宽容接受对象或字符串简写（"off" ≡ {"mode":"off"}）。
     *
     * @param raw 原始。
     * @return 返回解析结果的 Optional（缺失为空）。
     */
    public static Optional<LlmParams> fromJsonOrNull(Object raw) {
        Optional<Map<String, Object>> mapOpt = toParamMap(raw);
        if (mapOpt.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> m = mapOpt.get();
        ThinkingSpec thinking = parseThinking(m.get("thinking"));
        Optional<Map<String, Object>> extra = parseExtra(m.get("extra"));
        OptionalDouble temperature = numberAsDouble(m.get("temperature"));
        OptionalDouble topP = numberAsDouble(m.get("top_p"));
        OptionalInt maxTokens = numberAsInt(m.get("max_tokens"));
        if (allParamsAbsent(temperature, topP, maxTokens, thinking, extra)) {
            return Optional.empty();
        }
        return Optional.of(new LlmParams(
                temperature.isPresent() ? temperature.getAsDouble() : null,
                topP.isPresent() ? topP.getAsDouble() : null,
                maxTokens.isPresent() ? maxTokens.getAsInt() : null,
                normalizeThinkingMode(thinking.mode()), thinking.effort(),
                thinking.budget().isPresent() ? thinking.budget().getAsInt() : null,
                extra.orElse(null)));
    }

    /**
     * 判断宽容入口是否所有参数均缺失（G.CTL.01：拆分 7 条件判空）。
     *
     * @param temperature 温度。
     * @param topP        采样。
     * @param maxTokens   上限。
     * @param thinking    thinking 解析结果。
     * @param extra       透传扩展。
     * @return 全部缺失返回 true。
     */
    private static boolean allParamsAbsent(OptionalDouble temperature, OptionalDouble topP,
                                           OptionalInt maxTokens, ThinkingSpec thinking,
                                           Optional<Map<String, Object>> extra) {
        return temperature.isEmpty() && topP.isEmpty() && maxTokens.isEmpty()
                && thinking.mode() == null && thinking.effort() == null
                && thinking.budget().isEmpty() && extra.isEmpty();
    }

    /**
     * 把宽容入口的原始值归一成参数 Map（Map 直接用，JSON 字符串解析，其余视为未配置）。
     *
     * @param raw 原始。
     * @return 参数 Map（未配置或解析失败为空）。
     */
    @SuppressWarnings("unchecked")
    private static Optional<Map<String, Object>> toParamMap(Object raw) {
        if (raw instanceof Map<?, ?> map) {
            return Optional.of((Map<String, Object>) map);
        }
        if (!(raw instanceof String s)) {
            return Optional.empty();
        }
        if (s.isBlank()) {
            return Optional.empty();
        }
        try {
            Object parsed = MAPPER.readValue(s, Object.class);
            if (!(parsed instanceof Map)) {
                return Optional.empty();
            }
            return Optional.of((Map<String, Object>) parsed);
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }

    /**
     * 解析 thinking 字段（对象或字符串简写）。
     *
     * @param thinkingRaw 原始 thinking 值。
     * @return 解析结果（缺失时各字段为空）。
     */
    private static ThinkingSpec parseThinking(Object thinkingRaw) {
        if (thinkingRaw instanceof Map<?, ?> tm) {
            String mode = null;
            Object rawMode = tm.get("mode");
            if (rawMode != null) {
                mode = rawMode.toString();
            }
            String effort = null;
            Object rawEffort = tm.get("effort");
            if (rawEffort != null) {
                effort = rawEffort.toString();
            }
            OptionalInt budget = numberAsInt(tm.get("budgetTokens"));
            // 宽容别名：budget_tokens（下划线风格手写 JSON 常见）
            if (budget.isEmpty()) {
                budget = numberAsInt(tm.get("budget_tokens"));
            }
            return new ThinkingSpec(mode, effort, budget);
        }
        if (thinkingRaw instanceof String s) {
            // 简写："thinking":"off"
            return new ThinkingSpec(s, null, OptionalInt.empty());
        }
        return new ThinkingSpec(null, null, OptionalInt.empty());
    }

    /**
     * 解析 extra 字段并复制为可变字符串键 Map。
     *
     * @param extraRaw 原始 extra 值。
     * @return extra Map（缺失或为空时为空）。
     */
    private static Optional<Map<String, Object>> parseExtra(Object extraRaw) {
        if (!(extraRaw instanceof Map<?, ?> em) || em.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : em.entrySet()) {
            if (e.getKey() != null) {
                extra.put(e.getKey().toString(), e.getValue());
            }
        }
        return Optional.of(extra);
    }

    /**
     * thinking 字段解析结果。
     *
     * @param mode 模式。
     * @param effort 强度。
     * @param budget token 预算。
     */
    private record ThinkingSpec(String mode, String effort, OptionalInt budget) {
    }

    private static OptionalDouble numberAsDouble(Object v) {
        if (v instanceof Number n) {
            return OptionalDouble.of(n.doubleValue());
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                return OptionalDouble.of(Double.parseDouble(s.trim()));
            } catch (NumberFormatException ignored) {
                // 可忽略：非数字字符串按「参数未配置」处理，落到下方返回空值
            }
        }
        return OptionalDouble.empty();
    }

    private static OptionalInt numberAsInt(Object v) {
        if (v instanceof Number n) {
            return OptionalInt.of(n.intValue());
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                return OptionalInt.of(Integer.parseInt(s.trim()));
            } catch (NumberFormatException ignored) {
                // 可忽略：非数字字符串按「参数未配置」处理，落到下方返回空值
            }
        }
        return OptionalInt.empty();
    }
}

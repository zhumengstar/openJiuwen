/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.format;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import java.util.OptionalInt;

/**
 * 接口格式声明（网关参数方案 2026-09-09 §四）——「这个端点说什么格式的 OpenAI 兼容话」。
 * 协议层（chat/completions + Bearer + messages + SSE delta）各格式一致，差异在参数扩展约定：
 * 思考字段形态 / 思考力度与预算的参数路径 / 采样参数合法范围 / token 字段名。
 * 
 * <p><b>数据驱动</b>：一个格式一条注册记录（ApiFormatRegistry），官方文档变更 = 改注册记录 +
 * 更新快照单测，不动翻译代码。
 * 
 * <p><b>✓ 实测核实（2026-09-09 拉官方文档；2026-09-10 与第二来源交叉复核）</b>：deepseek
 * （deepseek/glm/qwen 三类，均据各厂商官方文档）。
 * openai/doubao/anthropic 待核实前 thinkingStyle=NONE 不进翻译白名单（发未核实字段上游可能 400 或静默忽略）。
 * 
 * <p><b>2026-09-10 交叉复核新增事实</b>：①GLM-5.3 effort 仅 low/high/max（5.2 七档）——档位是
 * 模型族能力，effortOptionsByModelPrefix 覆盖；②DeepSeek V4 思考模式下 temperature/top_p
 * 静默无效（不报错被忽略）——isSamplingIneffectiveWhenThinking 声明，翻译层照发但告警；
 * ③DeepSeek V4 max_tokens 含思维链（Qwen/GLM 仅回答）；④qwen3.8 的 reasoning_effort 与
 * thinking_budget 互斥（同发报错）——本格式力度统一走 budget 规避。
 *
 * @param id                           格式 id（model_config.provider 值域）
 * @param displayName                  展示名（批2 UI「接口格式」下拉）
 * @param thinkingStyle                思考字段形态（NONE=不翻译不发，防未核实字段打挂上游）
 * @param effortParamPath              思考力度参数路径（null=不支持；deepseek="reasoning_effort" 根级、
 *                                     glm="thinking.reasoning_effort" 嵌套）
 * @param budgetParamPath              思考预算参数路径（null=不支持；qwen="thinking_budget" 根级）
 * @param canToggleThinking            格式级能否关思考（模型族特例经 {@link #supportsThinkingToggle(String)} 覆盖）
 * @param temperatureLockedWhenThinking 思考开启时温度锁（实测三家国产均无锁；null=无锁）
 * @param temperatureRange             temperature 合法范围 [min,max]（范围是格式声明的一部分：
 *                                     给 GLM 发 1.5 会被上游拒）
 * @param topPRange                    top_p 合法范围 [min,max]
 * @param noToggleModelPrefixes        关不掉思考的模型名前缀（模型族特例，如 glm-5.3 / qwq；空=无）。
 *                                     批2 起数据化，供 UI 置灰与 {@link #supportsThinkingToggle(String)} 同源判定
 * @param noToggleModelContains        关不掉思考的模型名包含子串（如 qwen 的 -thinking；空=无）
 * @param effortOptions                思考力度可选档（空=该格式不支持 effort；glm 含 none/minimal 映射档；
 *                                     deepseek low/high/max）
 * @param effortOptionsByModelPrefix   模型族级档位覆盖（模型名前缀 → 该族实际档位；空=无覆盖）。
 *                                     档位是模型族能力不是格式能力：GLM-5.3 仅 low/high/max 而 5.2 七档
 *                                     （2026-09-10 核实），经 {@link #effortOptions(String)} 按模型名取
 * @param tokenField                   max_tokens 字段名（openai o 系/gpt-5 用 max_completion_tokens，
 *                                     特例见 {@link #tokenField(String)}）
 * @param isThinkingStreamRequired     思考开启是否强制流式（qwen 开源版仅流式；商业版 false）
 * @param isSamplingIneffectiveWhenThinking 思考开启时采样参数（temperature/top_p）被上游静默忽略
 *                                     （DeepSeek V4：不报错但无效，最难定位的坑）。翻译层照发但告警
 * @since v1.0.0
 */
public record ApiFormatSpec(
        String id,
        String displayName,
        ThinkingParamStyle thinkingStyle,
        String effortParamPath,
        String budgetParamPath,
        @JsonProperty("supportsThinkingToggle") boolean canToggleThinking,
        Double temperatureLockedWhenThinking,
        double[] temperatureRange,
        double[] topPRange,
        String[] noToggleModelPrefixes,
        String[] noToggleModelContains,
        String[] effortOptions,
        Map<String, String[]> effortOptionsByModelPrefix,
        String tokenField,
        @JsonProperty("thinkingRequiresStream") boolean isThinkingStreamRequired,
        @JsonProperty("samplingIneffectiveWhenThinking") boolean isSamplingIneffectiveWhenThinking) {
    /** 思考字段形态（§四 三态翻译规则按此展开）。 */
    public enum ThinkingParamStyle {
        /** 不发思考字段（未核实格式 / generic 逃生舱不乱发字段）。 */
        NONE,
        /** {"thinking":{"type":"enabled|disabled"[, "reasoning_effort":…]}} —— deepseek / glm。 */
        THINKING_TYPE,
        /** 根级 {"enable_thinking":true|false[, "thinking_budget":N]} —— qwen（百炼 OpenAI 兼容）。 */
        ENABLE_THINKING
    }

    // ===================== 模型族特例（能力声明精确到模型族，不只格式级）=====================

    /**
     * 该模型实际能否关思考：格式级默认之上叠加模型名特例（数据化数组，批2 起供 UI 同源判定）。
     * <ul>
     *   <li>glm：GLM-5.3 / 5.3-FLASH 只能开启（力度交 reasoning_effort）、GLM-4.7 / 4.5V 强制思考
     *       → noToggleModelPrefixes 含 glm-5.3* / glm-4.7* / glm-4.5v*；</li>
     *   <li>qwen：*-thinking*（仅思考模式）与 QwQ 关不掉 → noToggleModelContains 含 "-thinking"、
     *       noToggleModelPrefixes 含 "qwq"；qwen3.7-max-preview / qwen3.7-max-2026-05-17 两个仅思考
     *       快照同样关不掉 → 精确前缀入表（qwen3.7-max 本尊及 -2026-05-20/-2026-06-08 快照混合可关，
     *       不能裸写 qwen3.7-max 前缀误伤）；</li>
     *   <li>deepseek V4 单模型内切模式，可关。</li>
     * </ul>
     * UI 据此置灰并说明（如 "GLM-5.3 恒开思考，可用力度档控制强度"）。
     *
     * @param model 模型。
     * @return 返回处理结果。
     */
    public boolean supportsThinkingToggle(String model) {
        if (!canToggleThinking) {
            return false;
        }
        String m = model == null ? "" : model.trim().toLowerCase();
        for (String prefix : noToggleModelPrefixes) {
            if (m.startsWith(prefix)) {
                return false;
            }
        }
        for (String contains : noToggleModelContains) {
            if (m.contains(contains)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 该模型实际的 max_tokens 字段名：openai 格式下 o 系 / gpt-5 系不认 max_tokens，
     * 须发 max_completion_tokens（chat completions 老字段仅 gpt-4 及以前）。
     *
     * @param model 模型。
     * @return 返回令牌字段的结果。
     */
    public String tokenField(String model) {
        if ("openai".equals(id) && model != null) {
            String m = model.trim().toLowerCase();
            if (m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4") || m.startsWith("gpt-5")) {
                return "max_completion_tokens";
            }
        }
        return tokenField;
    }

    /**
     * 该模型实际可用的 effort 档位：格式级 effortOptions 之上按模型名前缀覆盖（无命中回落格式级）。
     * 与 {@link #supportsThinkingToggle(String)} 同构——档位收窄是模型族特例
     * （GLM-5.3 仅 low/high/max，5.2 七档），UI 下拉与翻译层告警同源取本方法。
     *
     * @param model 模型。
     * @return 返回处理结果。
     */
    public String[] effortOptions(String model) {
        if (model != null && effortOptionsByModelPrefix != null) {
            String m = model.trim().toLowerCase();
            for (Map.Entry<String, String[]> e : effortOptionsByModelPrefix.entrySet()) {
                if (m.startsWith(e.getKey())) {
                    return e.getValue();
                }
            }
        }
        return effortOptions;
    }

    /**
     * temperature 按格式范围钳制（越界防呆：写作链不能因参数越界被上游 400 打断——钳到边界 +
     * 告警日志由翻译层负责）；GLM 另限两位小数（官方要求，0.123 → 0.12）。
     *
     * @param v 参数 v。
     * @return 返回处理结果。
     */
    public double clampTemperature(double v) {
        double clamped = clamp(v, temperatureRange);
        if ("glm".equals(id)) {
            // G.TYP.04：glm 格式 temperatureRange 恒为 [0,1]（ApiFormatRegistry 静态钉死），钳制后
            // 恒非负；非负域上 HALF_UP 与 Math.round(x*100)/100.0 的 floor(x+0.5) 语义一致
            clamped = BigDecimal.valueOf(clamped).setScale(2, RoundingMode.HALF_UP).doubleValue();
        }
        return clamped;
    }

    /**
     * top_p 按格式范围钳制。 
     *
     * @param v 参数 v。
     * @return 返回处理结果。
     */
    public double clampTopP(double v) {
        return clamp(v, topPRange);
    }

    /**
     * max_tokens 按格式上限钳制（2026-09-13 灰度实证）：平台默认 llmMaxTokens=131072（128K），
     * 但百炼 qwen3.6-35B 的 max_tokens 上限为 65536——131072 直接 HTTP 400
     * （invalid_parameter_error "Range of max_tokens should be [1, 65536]"）→ 章节写作失败
     * （ch4 行业分析三次失败"异常: null"根因）。按格式区分上限，避免误伤支持 128K 的模型
     * （glm-5.2 / deepseek-v4 用 131072 正常）；超上限才钳，未超保持原值。
     *
     * @param v 参数 v。
     * @return 钳制后的上限；入参缺失返回 {@link OptionalInt#empty()}（G.MET.06：包装类型用 Optional）
     */
    public OptionalInt clampMaxTokens(Integer v) {
        if (v == null) {
            return OptionalInt.empty();
        }
        int max = switch (id) {
            case "qwen" -> 65536;      // qwen3.6-35B 实测上限 64K（百炼/硅基流动）
            case "glm" -> 131072;      // glm-5.2 128K（bigmodel.cn 支持）
            case "deepseek" -> 131072; // deepseek-v4 128K（实测写作正常）
            default -> Integer.MAX_VALUE;  // 未知格式不钳制（openai/doubao/anthropic/generic）
        };
        return OptionalInt.of(Math.max(1, Math.min(max, v)));
    }

    private static double clamp(double v, double[] range) {
        if (range == null || range.length < 2) {
            return v;
        }
        return Math.max(range[0], Math.min(range[1], v));
    }
}

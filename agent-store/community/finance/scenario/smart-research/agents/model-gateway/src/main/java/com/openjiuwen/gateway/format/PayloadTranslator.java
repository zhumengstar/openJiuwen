/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.format;

import com.openjiuwen.gateway.route.LlmParams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 请求翻译器（网关参数方案 2026-09-09 §三/§四）——统一参数模型 LlmParams 按「接口格式」声明
 * 翻译为上游请求字段。
 * 
 * <p><b>翻译即防呆</b>：GLM 温度钳 [0,1] 两位小数、top_p 钳 [0.01,1]；off 必须显式发（三家新
 * 系列默认开思考，off 是一等公民路径）；不支持关思考的模型族（glm-5.3、glm-4.7、glm-4.5v、
 * qwen 带 -thinking 后缀与 QwQ）收到 off 不发字段（上游会拒或静默忽略），warning 提示配置矛盾。
 * 2026-09-10 交叉复核补两告警：effort 档位不在模型族实际档位内（GLM-5.3 仅 low/high/max）
 * 照发但告警；DeepSeek V4 思考模式下 temperature/top_p 静默无效——照发但告警。
 *
 * @since v1.0.0
 */
public final class PayloadTranslator {
    private static final Logger log = LoggerFactory.getLogger(PayloadTranslator.class);

    private PayloadTranslator() { }

    /** 翻译结果：payload + 告警列表（钳制/配置矛盾，供调用方 log 与测试断言）。 */
    public record TranslationResult(Map<String, Object> payload, java.util.List<String> warnings) { }

    /**
     * 把 LlmParams 翻译进 payload（已含 model/messages 等基础字段，本方法追加参数字段）。
     * 五段：temperature（钳制，GLM 两位小数）→ top_p → max_tokens（字段名按格式）→ thinking 三态 → extra 透传。
     *
     * @param payload 负载。
     * @param params 参数。
     * @param spec 规格。
     * @param model 模型。
     * @return 返回应用的结果。
     */
    public static TranslationResult apply(Map<String, Object> payload, LlmParams params,
                                          ApiFormatSpec spec, String model) {
        java.util.List<String> warnings = new java.util.ArrayList<>();
        LlmParams effectiveParams = params;
        if (effectiveParams == null) {
            effectiveParams = LlmParams.EMPTY;
        }
        // 思考开启时部分格式采样参数静默无效（DeepSeek V4）：照发但告警，最难定位的坑前置暴露
        boolean isThinkingOn = LlmParams.THINKING_ON.equals(
                LlmParams.normalizeThinkingMode(effectiveParams.thinkingMode()));
        if (effectiveParams.temperature() != null) {
            double t = effectiveParams.temperature();
            double lo = spec.temperatureRange()[0];
            double hi = spec.temperatureRange()[1];
            if (t < lo || t > hi) {
                warnings.add("temperature=" + t + " 超出 " + spec.id() + " 范围 " + lo + "~" + hi + "，已钳制");
            }
            payload.put("temperature", spec.clampTemperature(t));
            if (spec.isSamplingIneffectiveWhenThinking() && isThinkingOn) {
                warnings.add("模型 " + model + " 思考模式下 temperature 不生效（上游静默忽略），建议关思考或去掉温度");
            }
        }
        if (effectiveParams.topP() != null) {
            double p = effectiveParams.topP();
            double lo = spec.topPRange()[0];
            double hi = spec.topPRange()[1];
            if (p < lo || p > hi) {
                warnings.add("top_p=" + p + " 超出 " + spec.id() + " 范围 " + lo + "~" + hi + "，已钳制");
            }
            payload.put("top_p", spec.clampTopP(p));
            if (spec.isSamplingIneffectiveWhenThinking() && isThinkingOn) {
                warnings.add("模型 " + model + " 思考模式下 top_p 不生效（上游静默忽略）");
            }
        }
        if (effectiveParams.maxTokens() != null) {
            payload.put(spec.tokenField(model), effectiveParams.maxTokens());
        }
        translateThinking(payload, effectiveParams, spec, model, warnings);
        if (effectiveParams.extra() != null) {
            for (Map.Entry<String, Object> e : effectiveParams.extra().entrySet()) {
                if (e.getKey() == null) {
                    continue;
                }
                payload.put(e.getKey(), e.getValue());
            }
        }
        return new TranslationResult(payload, warnings);
    }

    /**
     * 思考三态翻译（§四 三态翻译规则）：auto/格式 NONE → 不发；on → 按格式展开 enabled/true
     * （effort/budget 仅 on 发）；off → disabled/false（模型族不可关时不发 + warning）。
     * 
     * <p>公开入口（批3 step2）：写入目标为「请求体根级字段」的 Map——apply() 传 payload 本体，
     * agent-core 直连路径（ModelFactory）传待注入 extraFields 的收集 Map（extraFields 由
     * BaseModelClient.buildRequestParams 合并进请求体根级，形态一致）。恒开模型族收 off 不发字段
     * 仅告警（PayloadTranslatorSnapshotTest off 行为锁定）。
     *
     * @param payload 负载。
     * @param params 参数。
     * @param spec 规格。
     * @param model 模型。
     * @param warnings 告警列表。
     */
    public static void translateThinking(Map<String, Object> payload, LlmParams params,
                                         ApiFormatSpec spec, String model, java.util.List<String> warnings) {
        String mode = LlmParams.normalizeThinkingMode(params.thinkingMode());
        if (ApiFormatSpec.ThinkingParamStyle.NONE.equals(spec.thinkingStyle())
                || LlmParams.THINKING_AUTO.equals(mode)) {
            return;
        }
        boolean isOn = LlmParams.THINKING_ON.equals(mode);
        boolean isOff = LlmParams.THINKING_OFF.equals(mode);
        if (isOff && !spec.supportsThinkingToggle(model)) {
            warnings.add("模型 " + model + " 恒开思考，off 无法下发（建议改 effort 档控制强度）");
            return;
        }
        if (isOn) {
            // effort 档位按模型族实际档位校验（GLM-5.3 仅 low/high/max，5.2 七档）：
            // 照发（deepseek/GLM-5.2 上游会自行映射，收窄档位的模型族可能拒）但告警，杜绝静默
            if (params.thinkingEffort() != null && spec.effortParamPath() != null) {
                String[] allowed = spec.effortOptions(model);
                if (!java.util.Arrays.asList(allowed).contains(params.thinkingEffort())) {
                    warnings.add("effort=" + params.thinkingEffort() + " 不在模型 " + model + " 的档位 "
                            + java.util.Arrays.toString(allowed) + "，上游可能自行映射或拒绝");
                }
            }
            switch (spec.thinkingStyle()) {
                case THINKING_TYPE -> {
                    Map<String, Object> thinking = new LinkedHashMap<>();
                    thinking.put("type", "enabled");
                    if (spec.effortParamPath() != null && params.thinkingEffort() != null
                            && spec.effortParamPath().startsWith("thinking.")) {
                        thinking.put("reasoning_effort", params.thinkingEffort());
                    }
                    payload.put("thinking", thinking);
                    if (spec.effortParamPath() != null && params.thinkingEffort() != null
                            && !spec.effortParamPath().startsWith("thinking.")) {
                        payload.put(spec.effortParamPath(), params.thinkingEffort());
                    }
                }
                case ENABLE_THINKING -> {
                    payload.put("enable_thinking", Boolean.TRUE);
                    if (spec.budgetParamPath() != null && params.thinkingBudget() != null) {
                        payload.put(spec.budgetParamPath(), params.thinkingBudget());
                    }
                }
            }
        } else if (isOff) {
            switch (spec.thinkingStyle()) {
                case THINKING_TYPE -> payload.put("thinking", Map.of("type", "disabled"));
                case ENABLE_THINKING -> payload.put("enable_thinking", Boolean.FALSE);
            }
        } else {
            // 逻辑不可达：mode 已归一为 on/off（auto 在方法开头已提前返回）
            log.debug("thinking mode already normalized to on/off, branch unreachable, no-op");
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da;

import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;

/**
 * 真模型探针的采样参数单源（env 驱动）：{@code OPENJIUWEN_TEMPERATURE}／
 * {@code OPENJIUWEN_TOP_P} 未设时温度缺省 0.0、top_p 在 config 层不设（上游 builder 缺省
 * 0.1 仍会上送——core 的 topP 为原始 double，请求构造恒携带 top_p）。对采样参数有硬约束的
 * 端点（如仅收 temperature=1＋top_p=0.95）须两键齐配；探针不再私设与成员工厂分叉的字面量
 * （成员工厂的供源是 model map，见 {@code DaWorkflowRunner.buildMemberAgent}）。
 *
 * @since 0.1.3
 */
public final class ProbeSampling {
    private ProbeSampling() {
    }

    /**
     * 构建探针的模型请求配置（采样参数经 env 单源）。
     *
     * @param model 模型名
     * @param maxTokens max tokens
     * @return 请求配置
     */
    public static ModelRequestConfig request(final String model, final int maxTokens) {
        ModelRequestConfig.ModelRequestConfigBuilder builder = ModelRequestConfig.builder()
                .modelName(model).maxTokens(maxTokens)
                .temperature(envDouble("OPENJIUWEN_TEMPERATURE", 0.0));
        Double topP = envDouble("OPENJIUWEN_TOP_P", null);
        if (topP != null) {
            builder.topP(topP);
        }
        return builder.build();
    }

    private static Double envDouble(final String name, final Double fallback) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }
}

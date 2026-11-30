/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch.e2e;

/**
 * Real-LLM e2e 的环境门（OPENJIUWEN_* env，BigModel/GLM）。
 *
 * <p>历史上的最小 chat-completions 客户端（chat/流式/转义）已删：全套件唯一消费点是
 * {@link #envPresent()} 的 assumeTrue 门，请求通道由 SmartResearch 生产装配自身承担
 * （apiBase/apiKey 指向真实端点）——保留死客户端只会留下第三份 thinking 方言映射。
 */
final class LlmClient {
    private static final String BASE = System.getenv().getOrDefault("OPENJIUWEN_BASE_URL", "");
    private static final String KEY = System.getenv("OPENJIUWEN_API_KEY");

    private LlmClient() {
    }

    /**
     * 真实端点环境是否在场（缺任一即 assumeTrue 跳过——env 门是设计行为）。
     *
     * @return true 表示 OPENJIUWEN_API_KEY 与 OPENJIUWEN_BASE_URL 均已设置且非空
     */
    static boolean envPresent() {
        return KEY != null && !KEY.isBlank() && !BASE.isBlank();
    }
}
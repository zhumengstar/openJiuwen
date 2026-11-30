/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.deepagent;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.subagents.SubAgentConfig;

import java.util.List;

/**
 * 可叠加到 DeepAgentConfig.subagents(...) 的进程内审校子代理声明。
 *
 * @since 2026-09-24
 */
public final class DeepAgentSubagents {
    private DeepAgentSubagents() {
    }

    /**
     * 声明一个进程内审校子代理，用于挂进 DeepAgentConfig.subagents(...)。
     *
     * @return 单元素子代理配置列表
     */
    public static List<Object> reviewer() {
        return List.of(SubAgentConfig.builder()
                .agentCard(AgentCard.builder()
                        .name("reviewer")
                        .description("审校交付物文本，指出缺漏并给出修订意见")
                        .build())
                .systemPrompt("审校主代理给出的交付物文本，不直接操作文件。")
                .maxIterations(4)
                .build());
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.narration;

import com.moaagent.agent.interaction.narration.NarrationStage;
import com.moaagent.agent.interaction.narration.StageLatencyProfile;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * 部署端提供的跑批阶段时延画像。业务可替换 Provider 按候选/操作或配置中心快照选择画像。
 *
 * @param stages 阶段对应的预计总时延及长尾续接阈值，无默认行业数据
 * @since 0.1.0
 */
@ConfigurationProperties("moa.narration.latency")
public record StageLatencyProperties(Map<NarrationStage, StageLatencyProfile> stages) {
    public StageLatencyProperties {
        stages = stages == null ? Map.of() : Map.copyOf(stages);
    }
}

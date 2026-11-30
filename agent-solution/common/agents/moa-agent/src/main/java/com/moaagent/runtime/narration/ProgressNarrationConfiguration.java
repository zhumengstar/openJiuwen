/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.narration;

import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.interaction.narration.DefaultProgressNarrationProvider;
import com.moaagent.agent.interaction.narration.ProgressNarrationOverride;
import com.moaagent.agent.interaction.narration.ProgressNarrationProvider;
import com.moaagent.agent.interaction.narration.StageLatencyProfileProvider;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Optional;

/**
 * 业务按接口覆盖文案 Provider，调度和结束语义由框架统一负责。
 *
 * @since 0.1.0
 */
@AutoConfiguration(beforeName = {"com.moaagent.runtime.orchestration.MoaRuntimeAutoConfiguration",
        "com.moaagent.runtime.skill.NativeSkillConfiguration"})
@EnableConfigurationProperties({ProgressNarrationProperties.class, StageLatencyProperties.class})
public class ProgressNarrationConfiguration {
    @Bean
    @ConditionalOnMissingBean(ProgressNarrationProvider.class)
    ProgressNarrationProvider moaNarrationProvider(ObjectProvider<ProgressNarrationOverride> overrides) {
        return new DefaultProgressNarrationProvider(overrides.orderedStream().toList());
    }

    @Bean
    @ConditionalOnMissingBean(StageLatencyProfileProvider.class)
    StageLatencyProfileProvider moaStageLatencyProfiles(StageLatencyProperties properties) {
        return context -> Optional.ofNullable(properties.stages().get(context.stage()));
    }

    @Bean(destroyMethod = "close")
    ProgressNarrationCoordinator moaNarrationCoordinator(ProgressNarrationProvider provider,
            ProgressNarrationProperties properties, StageLatencyProfileProvider latencyProfiles) {
        return new ProgressNarrationCoordinator(provider, properties.settings(), latencyProfiles);
    }
}

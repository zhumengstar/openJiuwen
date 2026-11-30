/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.orchestration;

import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.routing.recognition.DefaultIntentCandidateResolver;
import com.moaagent.agent.routing.recognition.IntentCandidateResolver;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * 装配默认候选目录和解析器，允许业务通过 Bean 替换实现。
 *
 * @since 0.1.0
 */
@AutoConfiguration
@EnableConfigurationProperties(MoaOrchestrationProperties.class)
public class IntentCandidateConfiguration {
    @Bean
    @ConditionalOnMissingBean(CandidatePack.class)
    CandidatePack moaCandidatePack(MoaOrchestrationProperties properties) {
        return CandidatePack.loadLocation(properties.candidatePack());
    }

    @Bean
    @ConditionalOnMissingBean(IntentCandidateResolver.class)
    IntentCandidateResolver moaIntentCandidateResolver() {
        return new DefaultIntentCandidateResolver();
    }
}

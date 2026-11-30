/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.moaagent.agent.routing.cardinality.ModelTaskCardinalityAnalysis;
import com.moaagent.agent.routing.cardinality.TaskCardinalityAnalysis;
import com.openjiuwen.service.app.config.llm.LlmConfigResolver;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * 验证 TaskCardinalityConfiguration 的行为及回归场景。
 *
 * @since 0.1.0
 */
class TaskCardinalityConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(CardinalityConfiguration.class);

    @Test
    void defaultsToModelWithoutExternalCardinalityService() {
        context.run(current -> {
            assertThat(current).hasNotFailed().hasSingleBean(TaskCardinalityAnalysis.class);
            assertThat(current.getBean(TaskCardinalityAnalysis.class)).isInstanceOf(ModelTaskCardinalityAnalysis.class);
            assertThat(current.getBean(MoaOrchestrationProperties.class).arbitrationMaxTokens()).isEqualTo(1024);
            assertThat(current.getBean(MoaOrchestrationProperties.class).cardinalityMaxTokens()).isEqualTo(1024);
            assertThat(current.getBean(MoaOrchestrationProperties.class).arbitrationThinkingEnabled()).isFalse();
            assertThat(current.getBean(MoaOrchestrationProperties.class).cardinalityThinkingEnabled()).isFalse();
        });
        context.withPropertyValues("moa.orchestration.analysis-timeout=12s").run(current -> {
            assertThat(current).hasNotFailed().hasSingleBean(TaskCardinalityAnalysis.class);
            assertThat(current.getBean(TaskCardinalityAnalysis.class)).isInstanceOf(ModelTaskCardinalityAnalysis.class);
            assertThat(current.getBean(MoaOrchestrationProperties.class).analysisTimeout())
                    .isEqualTo(Duration.ofSeconds(12));
        });
    }

    @Test
    void invalidTimeoutFailsStartupWithoutFallback() {
        context.withPropertyValues("moa.orchestration.analysis-timeout=0s")
                .run(current -> assertThat(current).hasFailed());
    }

    @Test
    void bindsIndependentBudgetsAndRejectsNonpositiveValues() {
        context.withPropertyValues("moa.orchestration.arbitration-max-tokens=2048",
                "moa.orchestration.cardinality-max-tokens=512").run(current -> {
                    assertThat(current).hasNotFailed();
                    assertThat(current.getBean(MoaOrchestrationProperties.class).arbitrationMaxTokens())
                            .isEqualTo(2048);
                    assertThat(current.getBean(MoaOrchestrationProperties.class).cardinalityMaxTokens()).isEqualTo(512);
                });
        for (String name : new String[] {"arbitration-max-tokens", "cardinality-max-tokens"}) {
            for (int invalid : new int[] {0, -1}) {
                context.withPropertyValues("moa.orchestration." + name + "=" + invalid)
                        .run(current -> assertThat(current).hasFailed());
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(MoaOrchestrationProperties.class)
    static class CardinalityConfiguration {
        @Bean
        TaskCardinalityAnalysis taskCardinality(MoaOrchestrationProperties properties) {
            LlmConfigResolver resolver = mock(LlmConfigResolver.class);
            when(resolver.resolve()).thenReturn(ResolvedLlmConfig.builder().provider("OpenAI").apiKey("dummy")
                    .apiBase("http://127.0.0.1:9").modelName("dummy").timeout(Duration.ofSeconds(30))
                    .temperature(0.0).topP(0.8).sslVerify(true).build());
            var configuration = new MoaRuntimeAutoConfiguration(
                    new com.openjiuwen.service.app.config.ServiceProperties(),
                    new org.springframework.mock.env.MockEnvironment(),
                    new org.springframework.beans.factory.support.DefaultListableBeanFactory()
                            .getBeanProvider(com.moaagent.agent.interaction.narration
                                    .ProgressNarrationCoordinator.class));
            return configuration.moaTaskCardinalityAnalysis(resolver, new MoaProperties(null),
                    properties);
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.interaction.narration.DefaultProgressNarrationProvider;
import com.moaagent.agent.interaction.narration.NarrationContext;
import com.moaagent.agent.interaction.narration.NarrationPlan;
import com.moaagent.agent.interaction.narration.NarrationStage;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.interaction.narration.ProgressNarrationOverride;
import com.moaagent.agent.interaction.narration.ProgressNarrationProvider;
import com.moaagent.agent.interaction.narration.StageLatencyProfileProvider;
import com.moaagent.runtime.narration.ProgressNarrationConfiguration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * 验证话术默认开启、业务 Bean 让位、局部覆盖及配置校验。
 *
 * @since 0.1.0
 */
class ProgressNarrationConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ProgressNarrationConfiguration.class));

    @Test
    void defaultIsEnabledAndBusinessProviderOverridesByType() {
        runner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(ProgressNarrationProvider.class);
            assertThat(context.getBean(ProgressNarrationProvider.class))
                    .isExactlyInstanceOf(DefaultProgressNarrationProvider.class);
            assertThat(context.getBean(ProgressNarrationCoordinator.class).enabled()).isTrue();
        });
        ProgressNarrationProvider provider = context -> Optional.empty();
        runner.withPropertyValues("moa.narration.enabled=true")
                .withBean(ProgressNarrationProvider.class, () -> provider).run(context -> {
                    assertThat(context).hasNotFailed().doesNotHaveBean("moaNarrationProvider");
                    assertThat(context.getBean(ProgressNarrationProvider.class)).isSameAs(provider);
                    assertThat(context.getBean(ProgressNarrationCoordinator.class).enabled()).isTrue();
        });
    }

    @Test
    void defaultSkillProgressUsesTrustedTaskNameAndNeutralFallback() {
        runner.run(context -> {
            var provider = context.getBean(ProgressNarrationProvider.class);
            assertThat(provider.resolve(new NarrationContext("r", "o", "c", NarrationStage.SKILL_PROGRESS,
                    Map.of("action", "prepare", "task_display_name", "场地筛选预订"))).orElseThrow().sentences())
                    .containsExactly("正在为您准备「场地筛选预订」的办理。");
            assertThat(provider.resolve(new NarrationContext("r", "o", "c", NarrationStage.SKILL_PROGRESS,
                    Map.of("action", "prepare"))).orElseThrow().sentences())
                    .containsExactly("正在为您准备办理。");
        });
    }

    @Test
    void localOverrideChangesOnlyMatchingNarration() {
        ProgressNarrationOverride override = context -> context.stage() == NarrationStage.TASK_BINDING
                ? Optional.of(NarrationPlan.sentences(java.util.List.of("正在为您匹配专属服务。"), Duration.ofSeconds(2),
                        20))
                : Optional.empty();
        runner.withBean(ProgressNarrationOverride.class, () -> override).run(context -> {
            var provider = context.getBean(ProgressNarrationProvider.class);
            assertThat(provider.resolve(new NarrationContext("r", "o", "c", NarrationStage.TASK_BINDING, Map.of()))
                    .orElseThrow().sentences()).containsExactly("正在为您匹配专属服务。");
            assertThat(provider.resolve(new NarrationContext("r", "o", "c", NarrationStage.MODEL_MAIN, Map.of()))
                    .orElseThrow().sentences()).containsExactly("正在处理您的请求。");
        });
    }

    @Test
    void bindsStageProfilesAndBusinessBeanOverridesDefault() {
        runner.withPropertyValues("moa.narration.latency.stages.MODEL_MAIN.expected-duration=2500ms",
                "moa.narration.latency.stages.MODEL_MAIN.continuation-after=4s").run(context -> {
                    assertThat(context).hasNotFailed();
                    var profile = context.getBean(StageLatencyProfileProvider.class).resolve(new NarrationContext(
                            "request", "operation", "conversation", NarrationStage.MODEL_MAIN, Map.of()));
                    assertThat(profile.orElseThrow().expectedDuration()).isEqualTo(Duration.ofMillis(2500));
                });
        StageLatencyProfileProvider provider = context -> Optional.empty();
        runner.withBean(StageLatencyProfileProvider.class, () -> provider).run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean("moaStageLatencyProfiles");
            assertThat(context.getBean(StageLatencyProfileProvider.class)).isSameAs(provider);
        });
        runner.withPropertyValues("moa.narration.latency.stages.MODEL_MAIN.expected-duration=-1s",
                "moa.narration.latency.stages.MODEL_MAIN.continuation-after=4s")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void rejectsInvalidResourceLimits() {
        runner.withPropertyValues("moa.narration.max-requests=0").run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("moa.narration.request-lifetime=0s").run(context -> assertThat(context).hasFailed());
    }
}

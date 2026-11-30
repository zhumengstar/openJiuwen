/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.routing.recognition.CandidateResolutionContext;
import com.moaagent.agent.routing.recognition.DefaultIntentCandidateResolver;
import com.moaagent.agent.routing.recognition.IntentCandidateResolver;
import com.moaagent.agent.routing.recognition.RecalledIntent;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.List;

/**
 * 验证 IntentCandidateConfiguration 的行为及回归场景。
 *
 * @since 0.1.0
 */
class IntentCandidateConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(IntentCandidateConfiguration.class));

    @Test
    void defaultCatalogHasNoBusinessCapabilities() {
        context.run(current -> {
            assertThat(current).hasNotFailed().hasSingleBean(IntentCandidateResolver.class)
                    .hasSingleBean(CandidatePack.class);
            var resolver = current.getBean(IntentCandidateResolver.class);
            var catalog = current.getBean(CandidatePack.class);
            assertThat(resolver).isExactlyInstanceOf(DefaultIntentCandidateResolver.class);
            assertThat(catalog.cards()).isEmpty();
        });
    }

    @Test
    void configuredCatalogLoadsExplicitBusinessCapabilities() {
        context.withPropertyValues("moa.orchestration.candidate-pack=classpath:fixtures/routing.yaml")
                .run(current -> {
                    assertThat(current).hasNotFailed();
                    var resolver = current.getBean(IntentCandidateResolver.class);
                    var catalog = current.getBean(CandidatePack.class);
                    assertThat(catalog).isEqualTo(CandidatePack.loadFromClasspath("fixtures/routing.yaml"));
                    assertThat(resolver.resolve(reserveIntent("场地筛选预订"),
                            new CandidateResolutionContext("预约场地", null, catalog)))
                            .isNotEmpty().allMatch(candidate -> candidate.kind() == CandidateCard.Kind.AGENT);
                });
    }

    @Test
    void missingConfiguredCatalogDoesNotFallBackToDefault() {
        context.withPropertyValues("moa.orchestration.candidate-pack=classpath:candidates/missing.yaml")
                .run(current -> assertThat(current).hasFailed()
                        .getFailure().hasRootCauseInstanceOf(IllegalArgumentException.class));
    }

    @Test
    void businessBeanOverridesDefault() {
        IntentCandidateResolver business = new DefaultIntentCandidateResolver() {
            @Override
            public List<CandidateCard> resolve(RecalledIntent intent, CandidateResolutionContext context) {
                if ("场地服务".equals(intent.predomain())) {
                    return List.of();
                }
                return super.resolve(intent, context);
            }
        };
        context.withBean(IntentCandidateResolver.class, () -> business)
                .run(current -> {
                    assertThat(current).hasNotFailed().hasSingleBean(IntentCandidateResolver.class);
                    assertThat(current.getBean(IntentCandidateResolver.class)).isSameAs(business);
                });
    }

    @Test
    void businessCatalogIsNotSilentlyModified() {
        var catalog = new CandidatePack(List.of());
        context.withBean(CandidatePack.class, () -> catalog).run(current -> {
            assertThat(current).hasNotFailed().hasSingleBean(CandidatePack.class);
            assertThat(current.getBean(CandidatePack.class)).isSameAs(catalog);
        });
    }

    @Test
    void requireCandidateFailsClearlyInsteadOfFabricatingCapability() {
        assertThatThrownBy(() -> new CandidateResolutionContext("预约场地", null, new CandidatePack(List.of()))
                .requireCandidate("cap.skill.example"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cap.skill.example");
    }

    private static RecalledIntent reserveIntent(String intent) {
        return new RecalledIntent("场地服务", intent, "业务描述", "versatile-venue", intent);
    }
}

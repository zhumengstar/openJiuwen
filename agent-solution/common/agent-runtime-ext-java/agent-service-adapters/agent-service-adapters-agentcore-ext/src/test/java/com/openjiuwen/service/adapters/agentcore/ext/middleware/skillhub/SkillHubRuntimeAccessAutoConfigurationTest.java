/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.openjiuwen.OpenJiuwenSkillHubProvider;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.ExternalListFileLoader;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillManifestStore;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillPublicationCoordinator;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Path;

/**
 * SkillHubRuntimeAccessAutoConfiguration 的装配条件测试：默认关闭零 Bean；
 * runtime-access.enabled=true 时装配且不带启动期整批拉取生命周期（无 SkillHubManager Bean）。
 *
 * @since 2026-09-16
 */
class SkillHubRuntimeAccessAutoConfigurationTest {
    private static final String PREFIX = "openjiuwen.service.middleware.skillhub";

    @TempDir
    Path temporary;
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SkillHubRuntimeAccessAutoConfiguration.class));

    @Test
    void noBeanWhenDisabled() {
        runner.run(context -> assertThat(context).doesNotHaveBean(SkillHubRuntimeAccess.class));
    }

    @Test
    void beanAssembledWhenRuntimeAccessEnabled() {
        runner.withPropertyValues(
                PREFIX + ".runtime-access.enabled=true", PREFIX + ".endpoint=https://skillhub.example.com", PREFIX
                + ".local-dir=build/skills").run(context -> {
                    assertThat(context).hasSingleBean(SkillHubRuntimeAccess.class);
                    assertThat(context.getBean(SkillHubRuntimeAccess.class).isStarted()).isTrue();
                    // 不带启动期整批拉取生命周期
                    assertThat(context).doesNotHaveBean(SkillHubManager.class);
                });
    }

    @Test
    void startupChainUntouchedWhenOnlyRuntimeAccessEnabled() {
        runner.withPropertyValues(
                PREFIX + ".runtime-access.enabled=true", PREFIX + ".enabled=false", PREFIX
                + ".endpoint=https://skillhub.example.com", PREFIX + ".local-dir=build/skills").run(context -> {
                    assertThat(context).hasSingleBean(SkillHubRuntimeAccess.class);
                    assertThat(context).doesNotHaveBean(SkillHubManager.class);
                });
    }

    @Test
    void missingEndpoint_failsFast() {
        runner.withPropertyValues(PREFIX + ".runtime-access.enabled=true", PREFIX + ".local-dir=build/skills")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void unsupportedTypeSkipsOpenJiuwenProviderAndEndpoint() {
        runner.withPropertyValues(PREFIX + ".runtime-access.enabled=true", PREFIX + ".type=other").run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(SkillHubRuntimeAccess.class);
                    assertThatThrownBy(() -> context.getBean(SkillHubRuntimeAccess.class).search("skill"))
                            .isInstanceOf(SkillHubException.class).hasMessageContaining("UNSUPPORTED");
                    assertThat(context)
                            .doesNotHaveBean(
                            OpenJiuwenSkillHubProvider.class);
                });
    }

    @Test
    void synchronizationModeUsesPublishedStoreOnly() throws Exception {
        var coordinator = new SkillPublicationCoordinator();
        try (var store = new SkillManifestStore(temporary, "other", coordinator)) {
            store.initialize();
            runner.withBean(SkillManifestStore.class, () -> store)
                    .withBean(SkillPublicationCoordinator.class, () -> coordinator)
                    .withBean(ExternalListFileLoader.class, ExternalListFileLoader::new)
                    .withPropertyValues(
                    PREFIX + ".runtime-access.enabled=true", PREFIX + ".enabled=true", PREFIX + ".type=other")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        assertThat(context.getBean(SkillHubRuntimeAccess.class).search("")).isEmpty();
                        assertThat(context)
                                .doesNotHaveBean(
                                OpenJiuwenSkillHubProvider.class);
                    });
        }
    }
}

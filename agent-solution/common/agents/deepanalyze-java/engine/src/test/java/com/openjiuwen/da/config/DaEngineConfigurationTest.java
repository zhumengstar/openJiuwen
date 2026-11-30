/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mockConstruction;

import com.openjiuwen.harness.rails.ProgressiveToolRail;
import com.openjiuwen.harness.schema.DeepAgentConfig;

import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * DaEngineConfiguration.validateBackend 单测：backend 三键完备性 fail-fast 校验。
 *
 * @since 0.1.1
 */
class DaEngineConfigurationTest {
    @Test
    void validateBackend_completeBackend_passes() {
        // Given
        DaProperties properties = new DaProperties();
        properties.getModel().setBackend(Map.of("client_provider", "openai", "api_key", "k",
                "base_url", "https://model.example.com"));
        // When / Then
        assertThatCode(() -> DaEngineConfiguration.validateBackend(properties)).doesNotThrowAnyException();
    }

    @Test
    void validateBackend_missingApiKey_failsFast() {
        // Given：缺一键（core 会静默丢弃，宿主必须 fail-fast）
        DaProperties properties = new DaProperties();
        properties.getModel().setBackend(Map.of("client_provider", "openai", "base_url",
                "https://model.example.com"));
        // When / Then
        assertThatThrownBy(() -> DaEngineConfiguration.validateBackend(properties))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("api_key");
    }

    @Test
    void validateBackend_missingBaseUrlAndApiBase_failsFast() {
        // Given
        DaProperties properties = new DaProperties();
        properties.getModel().setBackend(Map.of("client_provider", "openai", "api_key", "k"));
        // When / Then
        assertThatThrownBy(() -> DaEngineConfiguration.validateBackend(properties))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("base_url");
    }

    @Test
    void validateBackend_apiBaseInsteadOfBaseUrl_passes() {
        // Given：api_base 与 base_url 等价可替
        DaProperties properties = new DaProperties();
        properties.getModel().setBackend(Map.of("client_provider", "openai", "api_key", "k",
                "api_base", "https://model.example.com"));
        // When / Then
        assertThatCode(() -> DaEngineConfiguration.validateBackend(properties)).doesNotThrowAnyException();
    }

    @Test
    void validateBackend_emptyBackend_failsFast() {
        // Given
        DaProperties properties = new DaProperties();
        // When / Then
        assertThatThrownBy(() -> DaEngineConfiguration.validateBackend(properties))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("client_provider");
    }

    @Test
    void buildProgressiveToolRail_disabledByDefault_returnsNull() {
        // Given：默认关——渐进披露改变模型可见工具面，按部署显式启用
        DaProperties properties = new DaProperties();
        // When / Then
        assertThat(DaEngineConfiguration.buildProgressiveToolRail(properties)).isEmpty();
    }

    @Test
    void buildProgressiveToolRail_enabledWithEmptyVisibleSets_failsFast() {
        // Given：白名单制过滤下空集=隐藏全部真工具，属配置腐坏
        DaProperties properties = new DaProperties();
        properties.getProgressiveTool().setEnabled(true);
        // When / Then
        assertThatThrownBy(() -> DaEngineConfiguration.buildProgressiveToolRail(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("empty-whitelist-hides-all-tools");
    }

    @Test
    void buildProgressiveToolRail_enabled_mapsConfigIntoRail() {
        // Given
        DaProperties properties = new DaProperties();
        DaProperties.ProgressiveTool config = properties.getProgressiveTool();
        config.setEnabled(true);
        config.setDefaultVisibleTools(List.of("kb_search", "read_file"));
        config.setAlwaysVisibleTools(List.of("ask_user"));
        config.setMaxLoadedTools(7);
        // When
        AtomicReference<DeepAgentConfig> configured = new AtomicReference<>();
        try (MockedConstruction<ProgressiveToolRail> rails = mockConstruction(ProgressiveToolRail.class,
                (rail, context) -> configured.set(DeepAgentConfig.class.cast(context.arguments().get(0))))) {
            ProgressiveToolRail rail = DaEngineConfiguration.buildProgressiveToolRail(properties).orElseThrow();
            assertThat(rails.constructed()).containsExactly(rail);

            // Then：默认可见集原样传入；常显集并入默认可见集与两个 meta 工具（rail 只放行常显集与已装载集）
            assertThat(configured.get().getProgressiveToolDefaultVisibleTools())
                    .containsExactlyInAnyOrder("kb_search", "read_file");
            assertThat(configured.get().getProgressiveToolAlwaysVisibleTools())
                    .containsExactly("ask_user", "kb_search", "read_file", "search_tools", "load_tools");
            assertThat(configured.get().getProgressiveToolMaxLoadedTools()).isEqualTo(7);
        }
    }

    @Test
    void buildProgressiveToolRail_onlyAlwaysVisibleNonEmpty_buildsRail() {
        // Given：默认集为空而常显集非空——白名单非空即合法（全延迟+常显豁免的部署形态）
        DaProperties properties = new DaProperties();
        properties.getProgressiveTool().setEnabled(true);
        properties.getProgressiveTool().setAlwaysVisibleTools(List.of("ask_user"));
        // When
        AtomicReference<DeepAgentConfig> configured = new AtomicReference<>();
        try (MockedConstruction<ProgressiveToolRail> rails = mockConstruction(ProgressiveToolRail.class,
                (rail, context) -> configured.set(DeepAgentConfig.class.cast(context.arguments().get(0))))) {
            ProgressiveToolRail rail = DaEngineConfiguration.buildProgressiveToolRail(properties).orElseThrow();
            assertThat(rails.constructed()).containsExactly(rail);

            // Then
            assertThat(configured.get().getProgressiveToolDefaultVisibleTools()).isEmpty();
            assertThat(configured.get().getProgressiveToolAlwaysVisibleTools())
                    .containsExactly("ask_user", "search_tools", "load_tools");
            assertThat(configured.get().getProgressiveToolMaxLoadedTools()).isEqualTo(20);
        }
    }

    @Test
    void askUserRailsFollowSwitch() {
        DaProperties off = new DaProperties();
        off.getAskUser().setEnabled(false);

        assertThat(DaEngineConfiguration.buildAskUserRails(new DaProperties())).hasSize(1);
        assertThat(DaEngineConfiguration.buildAskUserRails(new DaProperties()).get(0))
                .isInstanceOf(com.openjiuwen.harness.rails.interrupt.AskUserRail.class);
        assertThat(DaEngineConfiguration.buildAskUserRails(off)).isEmpty();
    }

    @Test
    void askUserToolCardFollowsSwitch() {
        com.openjiuwen.harness.schema.config.DeepAgentConfig.DeepAgentConfigBuilder on =
                com.openjiuwen.harness.schema.config.DeepAgentConfig.builder();
        com.openjiuwen.harness.schema.config.DeepAgentConfig.DeepAgentConfigBuilder off =
                com.openjiuwen.harness.schema.config.DeepAgentConfig.builder();
        DaProperties offProps = new DaProperties();
        offProps.getAskUser().setEnabled(false);

        DaEngineConfiguration.attachAskUserToolCard(new DaProperties(), on);
        DaEngineConfiguration.attachAskUserToolCard(offProps, off);

        assertThat(on.build().getTools()).hasSize(1);
        Object firstTool = on.build().getTools().get(0);
        if (!(firstTool instanceof com.openjiuwen.core.foundation.tool.Tool tool)) {
            throw new AssertionError("expected Tool but was: " + firstTool.getClass());
        }
        assertThat(tool.getCard().getName()).isEqualTo("ask_user");
        assertThat(off.build().getTools()).isEmpty();
    }
}

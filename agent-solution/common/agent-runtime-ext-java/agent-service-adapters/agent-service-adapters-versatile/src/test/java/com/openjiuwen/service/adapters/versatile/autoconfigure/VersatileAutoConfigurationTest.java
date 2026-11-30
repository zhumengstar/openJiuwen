/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.versatile.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Tests Versatile auto-configuration wiring.
 *
 * @since 2026-06-30
 */
class VersatileAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(VersatileAutoConfiguration.class));

    @Tag("smoke")
    @Test
    void onlyBindsPropertiesWhenConfigured() {
        runner.withPropertyValues(
                        "openjiuwen.service.versatile.url-template=https://example.test/{conversation_id}"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(VersatileProperties.class);
                    assertThat(context).doesNotHaveBean(AgentHandler.class);
                });
    }

    @Test
    void bindsVersatileConfigurationProperties() {
        runner.withPropertyValues(
                        "openjiuwen.service.versatile.url-template=https://example.test/{conversation_id}",
                        "openjiuwen.service.versatile.timeout=30s",
                        "openjiuwen.service.versatile.headers-template.Accept=text/event-stream",
                        "openjiuwen.service.versatile.forward-header-whitelist[0]=x-user-id",
                        "openjiuwen.service.versatile.result-node-name=AnswerNode"
                )
                .run(context -> {
                    VersatileProperties properties = context.getBean(VersatileProperties.class);

                    assertThat(properties.getUrlTemplate()).isEqualTo("https://example.test/{conversation_id}");
                    assertThat(properties.getTimeout()).hasSeconds(30);
                    assertThat(properties.getHeadersTemplate()).containsEntry("Accept", "text/event-stream");
                    assertThat(properties.getForwardHeaderWhitelist()).containsExactly("x-user-id");
                    assertThat(properties.getResultNodeName()).isEqualTo("AnswerNode");
                });
    }

    @Test
    void doesNotRegisterAgentHandlerForAnyHandlerType() {
        runner.withPropertyValues(
                        "openjiuwen.service.handler=versatile",
                        "openjiuwen.service.versatile.url-template=https://example.test/{conversation_id}"
                )
                .run(context -> assertThat(context).doesNotHaveBean(AgentHandler.class));
    }

    @Test
    void doesNotRegisterAgentHandlerWhenUrlTemplateIsMissing() {
        runner.withPropertyValues("openjiuwen.service.handler=versatile")
                .run(context -> assertThat(context).doesNotHaveBean(AgentHandler.class));
    }

    @Test
    void backfillsGlobalAgentIdForConversationIdPrefixRewrite() {
        runner.withPropertyValues(
                        "openjiuwen.service.versatile.url-template=https://example.test/{conversation_id}",
                        "openjiuwen.service.versatile.conversation-id-prefix-agent-id=true",
                        "openjiuwen.service.agent-id=agent_card_l1"
                )
                .run(context -> {
                    VersatileProperties properties = context.getBean(VersatileProperties.class);

                    assertThat(properties.isConversationIdPrefixAgentId()).isTrue();
                    assertThat(properties.getAgentId()).isEqualTo("agent_card_l1");
                });
    }

    @Test
    void keepsExplicitlyConfiguredAgentIdUnderVersatilePrefix() {
        runner.withPropertyValues(
                        "openjiuwen.service.versatile.url-template=https://example.test/{conversation_id}",
                        "openjiuwen.service.versatile.agent-id=versatile_custom",
                        "openjiuwen.service.agent-id=agent_card_l1"
                )
                .run(context -> {
                    VersatileProperties properties = context.getBean(VersatileProperties.class);

                    assertThat(properties.getAgentId()).isEqualTo("versatile_custom");
                });
    }

    @Test
    void leavesAgentIdNullWhenNoGlobalAgentIdConfigured() {
        runner.withPropertyValues(
                        "openjiuwen.service.versatile.url-template=https://example.test/{conversation_id}"
                )
                .run(context -> {
                    VersatileProperties properties = context.getBean(VersatileProperties.class);

                    assertThat(properties.getAgentId()).isNull();
                });
    }
}

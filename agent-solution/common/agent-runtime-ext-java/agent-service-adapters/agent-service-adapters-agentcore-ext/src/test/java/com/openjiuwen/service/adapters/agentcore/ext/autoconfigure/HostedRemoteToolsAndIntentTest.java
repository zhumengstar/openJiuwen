/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.openjiuwen.agents.intent.api.IntentSuite;
import com.openjiuwen.agents.intent.model.IntentDefinition;
import com.openjiuwen.agents.intent.spi.IntentMatcher;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.service.adapters.agentcore.agentfw.CoreRunnerLifecycleCoordinator;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.RuntimeIntentCatalogCoordinator;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.autoconfigure.A2AAutoConfiguration;
import com.openjiuwen.service.app.autoconfigure.HostedRuntimeAutoConfiguration;
import com.openjiuwen.service.app.hosting.HostedLifecycleCoordinator;
import com.openjiuwen.service.app.hosting.HostedRemoteAgentCatalogs;
import com.openjiuwen.service.app.hosting.HostedRuntimeCatalog;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;

import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentSkill;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;

/** Verifies Query-time tool installation and Intent candidates use the same effective instance directory. */
class HostedRemoteToolsAndIntentTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void queriesAndLateDiscoveryRespectInstanceCatalogs(boolean isIntentEnabled) {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(HostedRuntimeAutoConfiguration.class,
                        A2AAutoConfiguration.class, AgentCoreExtAutoConfiguration.class, IntentAutoConfiguration.class))
                .withUserConfiguration(Handlers.class)
                .withBean(IntentMatcher.class, () -> context -> List.of())
                .withPropertyValues("spring.application.name=remote-tools-test",
                        "openjiuwen.service.intent.enabled=" + isIntentEnabled,
                        "openjiuwen.service.intent.expose-agent-card-tools=true",
                        "openjiuwen.service.a2a.agents.a.remote-agents[0].name=shared",
                        "openjiuwen.service.a2a.agents.a.remote-agents[0].url=http://local",
                        "openjiuwen.service.a2a.agents.a.remote-agents[1].name=extra",
                        "openjiuwen.service.a2a.agents.a.remote-agents[1].url=http://extra")
                .run(context -> verifyInstanceCatalogs(context, isIntentEnabled));
    }

    private static void verifyInstanceCatalogs(AssertableApplicationContext context, boolean isIntentEnabled) {
        assertThat(context).hasNotFailed();
        var global = context.getBean(A2ARemoteAgentCardRegistry.class);
        global.register("shared", card("global"));
        global.register("common", card("common"));
        var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
        lifecycle.runInitPhase();
        try {
            var catalog = context.getBean(HostedRuntimeCatalog.class);
            var local = context.getBean(HostedRemoteAgentCatalogs.class).catalog("a");
            var first = inspectableHandler(catalog, "a");
            var second = inspectableHandler(catalog, "b");
            first.query(new ServeRequest());
            second.query(new ServeRequest());
            assertThat(first.toolNames()).contains("common").doesNotContain("shared", "extra");
            assertThat(second.toolNames()).contains("shared", "common").doesNotContain("extra");
            local.register("shared", card("local"));
            local.register("extra", card("extra"));
            global.register("late-global", card("late"));
            first.query(new ServeRequest());
            second.query(new ServeRequest());
            assertThat(first.toolNames()).contains("shared", "common", "extra", "late-global");
            assertThat(second.toolNames()).contains("shared", "common", "late-global")
                    .doesNotContain("extra");
            assertThat(first.description("shared")).isEqualTo("local operations");
            assertThat(second.description("shared")).isEqualTo("global operations");
            if (isIntentEnabled) {
                IntentSuite localSuite = catalog.resolve("a").extension(IntentSuite.class).orElseThrow();
                IntentSuite globalSuite = context.getBean(IntentSuite.class);
                assertThat(localSuite).isNotSameAs(globalSuite);
                assertThat(intentIds(localSuite)).contains("a2a:shared:local", "a2a:extra:extra",
                        "a2a:common:common", "a2a:late-global:late").doesNotContain("a2a:shared:global");
                assertThat(intentIds(globalSuite)).contains("a2a:shared:global", "a2a:common:common",
                        "a2a:late-global:late").doesNotContain("a2a:shared:local", "a2a:extra:extra");
                assertThat(catalog.resolve("a").extension(RuntimeIntentCatalogCoordinator.class))
                        .isPresent();
            }
        } finally {
            lifecycle.runShutdownPhase();
        }
    }

    private static InspectableHandler inspectableHandler(HostedRuntimeCatalog catalog, String agentId) {
        if (catalog.resolve(agentId).handler() instanceof InspectableHandler handler) {
            return handler;
        }
        throw new AssertionError("Expected InspectableHandler for agent " + agentId);
    }

    private static List<String> intentIds(IntentSuite suite) {
        return suite.snapshot().initializedIntents().matchableIntents().stream().map(IntentDefinition::id).toList();
    }

    private static org.a2aproject.sdk.spec.AgentCard card(String skill) {
        return org.a2aproject.sdk.spec.AgentCard.builder().name(skill).description(skill).version("1.0")
                .capabilities(new AgentCapabilities(false, false, false, null))
                .defaultInputModes(List.of("text/plain")).defaultOutputModes(List.of("text/plain"))
                .skills(List.of(new AgentSkill(skill, skill, skill + " operations", List.of(), List.of(),
                        List.of("text/plain"), List.of("text/plain"), List.of())))
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", "http://localhost/" + skill, null, "1.0")))
                .build();
    }

    @Configuration(proxyBeanMethods = false)
    static class Handlers extends HostedExtAssemblyTest.Handlers {
        @Override
        @Bean
        CoreRunnerLifecycleCoordinator coreLifecycle() {
            return mock(CoreRunnerLifecycleCoordinator.class);
        }

        @Override
        @Bean(destroyMethod = "")
        JiuwenCoreAgentExtHandler first() {
            return new InspectableHandler("a");
        }

        @Override
        @Bean(destroyMethod = "")
        JiuwenCoreAgentExtHandler second() {
            return new InspectableHandler("b");
        }
    }

    static class InspectableHandler extends JiuwenCoreAgentExtHandler {
        private final DeepAgent target;

        InspectableHandler(String id) {
            this(new DeepAgent(AgentCard.builder().id(id).name(id).build(),
                    DeepAgentConfig.builder().enableTaskLoop(false).build(), null));
        }

        private InspectableHandler(DeepAgent target) {
            super(target);
            this.target = target;
        }

        @Override
        public void start() {
            // No model/Runner is needed to exercise the production pre-execution installers.
        }

        @Override
        public void stop() {
            // This fixture owns no Runner resources.
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            installBeforeRun(target);
            return new QueryResponse(Map.of("tools", toolNames()), request.getConversationId());
        }

        List<String> toolNames() {
            return target.getAgent().getAbilityManager().listToolInfo().stream().map(tool -> tool.getName()).toList();
        }

        String description(String name) {
            return target.getAgent().getAbilityManager().listToolInfo().stream()
                    .filter(tool -> name.equals(tool.getName())).findFirst().orElseThrow().getDescription();
        }
    }
}

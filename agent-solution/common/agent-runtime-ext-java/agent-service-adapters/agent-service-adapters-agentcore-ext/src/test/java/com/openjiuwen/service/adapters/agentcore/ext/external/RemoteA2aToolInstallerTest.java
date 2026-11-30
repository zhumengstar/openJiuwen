/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.external;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/**
 * Tests remote A2A tool installation behavior.
 *
 * @since 2026-06-30
 */
@ExtendWith(OutputCaptureExtension.class)
class RemoteA2aToolInstallerTest {
    private final LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
    private LogLevel originalLogLevel;

    @BeforeEach
    void enableInstallerLogs() {
        String loggerName = RemoteA2aToolInstaller.class.getName();
        var configuration = logging.getLoggerConfiguration(loggerName);
        originalLogLevel = configuration == null ? null : configuration.getConfiguredLevel();
        logging.setLogLevel(loggerName, LogLevel.INFO);
    }

    @AfterEach
    void restoreInstallerLogs() {
        logging.setLogLevel(RemoteA2aToolInstaller.class.getName(), originalLogLevel);
    }

    @Tag("smoke")
    @Test
    void installsRailToolCardIntoBaseAgent(CapturedOutput output) {
        ReActAgent agent = reactAgent();
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("agent-b", callableRemoteCard());
        RemoteA2aToolInstaller installer = RemoteA2aToolInstaller.create(registry);

        installer.install(agent);
        installer.install(agent);

        assertThat(agent.getAbilityManager().listToolInfo())
                .filteredOn(tool -> "agent-b".equals(tool.getName()))
                .singleElement()
                .satisfies(tool -> {
                    assertThat(tool.getDescription()).isEqualTo("Remote skill");
                    assertThat(tool.getParameters()).containsEntry("type", "object");
                });
        assertThat(agent.getAbilityManager().listToolInfo())
                .noneMatch(tool -> "agent-b-2".equals(tool.getName()));
        assertThat(output).contains("Installed remote A2A interrupt rail")
                .contains("tools=[agent-b]")
                .contains("rail=RemoteA2aInterruptRail");
    }

    @Test
    void skipsStringAgentIdMode(CapturedOutput output) {
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("agent-b", callableRemoteCard());
        RemoteA2aToolInstaller installer = RemoteA2aToolInstaller.create(registry);

        installer.install("agent-id");

        assertThat(output).contains("agent-id mode cannot install remote A2A tools in v1");
    }

    @Test
    void installsRailToolCardIntoDeepAgentInternalAbilityManager() {
        DeepAgent deepAgent = new DeepAgent(AgentCard.builder()
                .id("deep-agent-a")
                .name("Deep Agent A")
                .description("Deep Agent A")
                .build(), DeepAgentConfig.builder().enableTaskLoop(false).build(), null);
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("agent-b", callableRemoteCard());
        RemoteA2aToolInstaller installer = RemoteA2aToolInstaller.create(registry);

        installer.install(deepAgent);

        assertThat(deepAgent.getAgent().getAbilityManager().listToolInfo())
                .filteredOn(tool -> "agent-b".equals(tool.getName()))
                .singleElement()
                .satisfies(tool -> assertThat(tool.getDescription()).isEqualTo("Remote skill"));
    }

    @Test
    void usesRemoteSkillDescriptionsForInjectedToolDescription() {
        ReActAgent agent = reactAgent();
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("agent-b", remoteCard("Remote card fallback description", List.of(
                skill("Process account balance queries"),
                skill("Handle transfer workflow requests"))));
        RemoteA2aToolInstaller installer = RemoteA2aToolInstaller.create(registry);

        installer.install(agent);

        assertThat(agent.getAbilityManager().listToolInfo())
                .filteredOn(tool -> "agent-b".equals(tool.getName()))
                .singleElement()
                .satisfies(tool -> assertThat(tool.getDescription())
                        .contains("Process account balance queries")
                        .contains("Handle transfer workflow requests")
                        .doesNotContain("Remote card fallback description"));
    }

    @Test
    void skipsToolInjectionWhenRemoteCardIsMissing() {
        assertRemoteAgentNotInjected(null);
    }

    @Test
    void skipsToolInjectionWhenRemoteCardSkillsAreEmpty() {
        assertRemoteAgentNotInjected(remoteCard("Remote card fallback description", List.of()));
    }

    @Test
    void installsToolAfterSkippedRegistryEntryGainsSkills() {
        ReActAgent agent = reactAgent();
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("agent-b", remoteCard("Remote card fallback description", List.of()));
        RemoteA2aToolInstaller installer = RemoteA2aToolInstaller.create(registry);

        installer.install(agent);
        assertThat(agent.getAbilityManager().listToolInfo())
                .noneMatch(tool -> "agent-b".equals(tool.getName()));

        registry.register("agent-b", callableRemoteCard());
        installer.install(agent);

        assertThat(agent.getAbilityManager().listToolInfo())
                .filteredOn(tool -> "agent-b".equals(tool.getName()))
                .singleElement()
                .satisfies(tool -> assertThat(tool.getDescription()).isEqualTo("Remote skill"));
    }

    @Test
    void keepsRegistryEntryNameAsToolNameWhenRemoteCardNameDiffers() {
        ReActAgent agent = reactAgent();
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("agent-b", remoteCard("Remote card fallback description", List.of(skill("Remote skill"))));
        RemoteA2aToolInstaller installer = RemoteA2aToolInstaller.create(registry);

        installer.install(agent);

        assertThat(agent.getAbilityManager().listToolInfo())
                .filteredOn(tool -> "agent-b".equals(tool.getName()))
                .singleElement()
                .satisfies(tool -> {
                    assertThat(tool.getName()).isEqualTo("agent-b");
                    assertThat(tool.getDescription()).isEqualTo("Remote skill");
                });
        assertThat(agent.getAbilityManager().listToolInfo())
                .noneMatch(tool -> "Remote Agent B".equals(tool.getName()));
    }

    @Test
    void preservesRegistryEntryNameAsToolNameWithoutFormatValidation() {
        ReActAgent agent = reactAgent();
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("Agent B", callableRemoteCard());
        RemoteA2aToolInstaller installer = RemoteA2aToolInstaller.create(registry);

        installer.install(agent);

        assertThat(agent.getAbilityManager().listToolInfo())
                .filteredOn(tool -> "Agent B".equals(tool.getName()))
                .singleElement()
                .satisfies(tool -> assertThat(tool.getDescription()).isEqualTo("Remote skill"));
    }

    @Test
    void preservesRegistryEntryNameAsToolNameWithoutTrimming() {
        ReActAgent agent = reactAgent();
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register(" agent-b ", callableRemoteCard());
        RemoteA2aToolInstaller installer = RemoteA2aToolInstaller.create(registry);

        installer.install(agent);

        assertThat(agent.getAbilityManager().listToolInfo())
                .filteredOn(tool -> " agent-b ".equals(tool.getName()))
                .singleElement()
                .satisfies(tool -> assertThat(tool.getDescription()).isEqualTo("Remote skill"));
        assertThat(agent.getAbilityManager().listToolInfo())
                .noneMatch(tool -> "agent-b".equals(tool.getName()));
    }

    @Test
    void installsNewRegistryEntriesIncrementally() {
        ReActAgent agent = reactAgent();
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("agent-b", callableRemoteCard());
        RemoteA2aToolInstaller installer = RemoteA2aToolInstaller.create(registry);

        installer.install(agent);
        registry.register("agent-c", callableRemoteCard());
        installer.install(agent);

        assertThat(agent.getAbilityManager().listToolInfo())
                .extracting(tool -> tool.getName())
                .contains("agent-b", "agent-c")
                .doesNotContain("agent-b-2", "agent-c-2");
    }

    @Test
    void concurrentInstallDoesNotDuplicateRemoteTool() throws Exception {
        ReActAgent agent = reactAgent();
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("agent-b", callableRemoteCard());
        RemoteA2aToolInstaller installer = RemoteA2aToolInstaller.create(registry);
        int workers = 8;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(workers);
        List<CompletableFuture<Void>> tasks = IntStream.range(0, workers)
                .mapToObj(index -> CompletableFuture.runAsync(() -> {
                    try {
                        start.await();
                        installer.install(agent);
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    } finally {
                        done.countDown();
                    }
                }))
                .toList();

        start.countDown();
        CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(agent.getAbilityManager().listToolInfo())
                .filteredOn(tool -> "agent-b".equals(tool.getName()))
                .singleElement();
    }

    @Test
    void updatedCatalogSkillReplacesTheInstalledToolDescription() {
        ReActAgent agent = reactAgent();
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("agent-b", remoteCard("Remote card fallback description", List.of(skill("Remote skill"))));
        RemoteA2aToolInstaller installer = RemoteA2aToolInstaller.create(registry);
        installer.install(agent);

        // FEAT-062 problem 12: the catalog update must reach the model-visible
        // tool on the next install, not stay pinned to the first definition
        registry.register("agent-b", remoteCard("Remote card fallback description",
                List.of(skill("Updated skill"))));
        installer.install(agent);

        assertThat(agent.getAbilityManager().listToolInfo())
                .filteredOn(tool -> "agent-b".equals(tool.getName()))
                .singleElement()
                .satisfies(tool -> assertThat(tool.getDescription()).isEqualTo("Updated skill"));
    }

    @Test
    void removedCatalogEntryUninstallsTheTool() {
        ReActAgent agent = reactAgent();
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("agent-b", callableRemoteCard());
        RemoteA2aToolInstaller installer = RemoteA2aToolInstaller.create(registry);
        installer.install(agent);
        assertThat(agent.getAbilityManager().listToolInfo())
                .filteredOn(tool -> "agent-b".equals(tool.getName()))
                .singleElement();

        // FEAT-062 problem 12: the catalog removal must uninstall the stale
        // remote tool instead of leaving it visible to the model
        registry.remove("agent-b");
        installer.install(agent);

        assertThat(agent.getAbilityManager().listToolInfo())
                .noneMatch(tool -> "agent-b".equals(tool.getName()));
    }

    @Test
    void fullCatalogLifecycleReinstallsAfterRemoval() {
        ReActAgent agent = reactAgent();
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        RemoteA2aToolInstaller installer = RemoteA2aToolInstaller.create(registry);

        installer.install(agent);
        assertThat(agent.getAbilityManager().listToolInfo())
                .noneMatch(tool -> "agent-b".equals(tool.getName()));

        registry.register("agent-b", callableRemoteCard());
        installer.install(agent);
        assertThat(agent.getAbilityManager().listToolInfo())
                .filteredOn(tool -> "agent-b".equals(tool.getName()))
                .singleElement()
                .satisfies(tool -> assertThat(tool.getDescription()).isEqualTo("Remote skill"));

        registry.register("agent-b", remoteCard("Remote card fallback description", List.of(skill("Updated skill"))));
        installer.install(agent);
        assertThat(agent.getAbilityManager().listToolInfo())
                .filteredOn(tool -> "agent-b".equals(tool.getName()))
                .singleElement()
                .satisfies(tool -> assertThat(tool.getDescription()).isEqualTo("Updated skill"));

        registry.remove("agent-b");
        installer.install(agent);
        assertThat(agent.getAbilityManager().listToolInfo())
                .noneMatch(tool -> "agent-b".equals(tool.getName()));

        registry.register("agent-b", callableRemoteCard());
        installer.install(agent);
        assertThat(agent.getAbilityManager().listToolInfo())
                .filteredOn(tool -> "agent-b".equals(tool.getName()))
                .singleElement()
                .satisfies(tool -> assertThat(tool.getDescription()).isEqualTo("Remote skill"));
    }

    private static void assertRemoteAgentNotInjected(org.a2aproject.sdk.spec.AgentCard remoteCard) {
        ReActAgent agent = reactAgent();
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("agent-b", remoteCard);
        RemoteA2aToolInstaller installer = RemoteA2aToolInstaller.create(registry);

        installer.install(agent);

        assertThat(agent.getAbilityManager().listToolInfo())
                .noneMatch(tool -> "agent-b".equals(tool.getName()));
    }

    private static ReActAgent reactAgent() {
        return new ReActAgent(AgentCard.builder()
                .id("agent-a")
                .name("Agent A")
                .description("Agent A")
                .build());
    }

    private static org.a2aproject.sdk.spec.AgentCard callableRemoteCard() {
        return remoteCard("Remote card fallback description", List.of(skill("Remote skill")));
    }

    private static org.a2aproject.sdk.spec.AgentCard remoteCard(String description,
            List<org.a2aproject.sdk.spec.AgentSkill> skills) {
        return org.a2aproject.sdk.spec.AgentCard.builder()
                .name("Remote Agent B")
                .description(description)
                .version("1.0")
                .capabilities(new org.a2aproject.sdk.spec.AgentCapabilities(true, false, false, List.of()))
                .defaultInputModes(List.of())
                .defaultOutputModes(List.of())
                .skills(skills)
                .securitySchemes(Map.of())
                .securityRequirements(List.of())
                .supportedInterfaces(List.of(new org.a2aproject.sdk.spec.AgentInterface("jsonrpc",
                        "http://remote/a2a/", null, "1.0")))
                .signatures(List.of())
                .additionalInterfaces(List.of())
                .build();
    }

    private static org.a2aproject.sdk.spec.AgentSkill skill(String description) {
        return new org.a2aproject.sdk.spec.AgentSkill("skill-id", "Skill", description, List.of(), List.of(),
                List.of(), List.of(), List.of());
    }
}

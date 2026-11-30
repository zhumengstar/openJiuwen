/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.openjiuwen.agents.reactrails.loopforest.execution.ForkTool;
import com.openjiuwen.agents.reactrails.loopforest.reanchor.GoalContract;
import com.openjiuwen.agents.reactrails.loopforest.search.WikipediaSearchTool;
import com.openjiuwen.agents.reactrails.loopforest.verification.VetoContract;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/** Tests installation and execution behavior of the loop-forest suite. */
class LoopForestSuiteTest {
    @BeforeEach
    @AfterEach
    void removeBuiltinTools() {
        Runner.resourceMgr().removeTool("web_search", null, TagMatchStrategy.ANY, true);
        Runner.resourceMgr().removeTool("fork_subtask", null, TagMatchStrategy.ANY, true);
    }

    @Test
    void rejectsEquivalentProcessGlobalToolsAcrossHosts() {
        ReActAgent first = new ReActAgent(AgentCard.builder().name("suite-first").build());
        ReActAgent second = new ReActAgent(AgentCard.builder().name("suite-second").build());
        LoopForestSuite suite = LoopForestSuite.builder()
                .searchBackend(LoopForestSuite.BuiltinSearchBackend.WIKIPEDIA).build();

        try (LoopForestSuite.Installation installed = suite.install(first)) {
            Object firstSearch = Runner.resourceMgr().getTool("web_search");
            assertThatThrownBy(() -> suite.install(second))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("web_search");
            assertThat(Runner.resourceMgr().getTool("web_search")).isSameAs(firstSearch);
            assertThat(first.getAbilityManager().get("web_search")).isPresent();
            assertThat(second.getAbilityManager().get("web_search")).isEmpty();
            assertThat(second.getAbilityManager().get("fork_subtask")).isEmpty();
        }
        assertThat(Runner.resourceMgr().getTool("web_search")).isNull();
    }

    @Test
    void rejectsDuplicateForkToolAcrossHosts() {
        ReActAgent first = new ReActAgent(AgentCard.builder().name("suite-fork-first").build());
        ReActAgent second = new ReActAgent(AgentCard.builder().name("suite-fork-second").build());
        LoopForestSuite suite = LoopForestSuite.builder().build();

        try (LoopForestSuite.Installation installed = suite.install(first)) {
            Object firstFork = Runner.resourceMgr().getTool("fork_subtask");
            assertThatThrownBy(() -> suite.install(second))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("fork_subtask");
            assertThat(Runner.resourceMgr().getTool("fork_subtask")).isSameAs(firstFork);
            assertThat(second.getAbilityManager().get("fork_subtask")).isEmpty();
        }
    }

    @Test
    void rejectsConflictingProcessGlobalToolDefinition() {
        ReActAgent first = new ReActAgent(AgentCard.builder().name("suite-first").build());
        ReActAgent second = new ReActAgent(AgentCard.builder().name("suite-second").build());

        LoopForestSuite.builder().searchBackend(LoopForestSuite.BuiltinSearchBackend.WIKIPEDIA)
                .build().install(first);
        Object firstSearch = Runner.resourceMgr().getTool("web_search");

        LoopForestSuite conflictingSuite = LoopForestSuite.builder().searchApiKey("test-key").build();
        assertThatThrownBy(() -> conflictingSuite.install(second))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("web_search");
        assertThat(Runner.resourceMgr().getTool("web_search")).isSameAs(firstSearch);
        assertThat(second.getAbilityManager().get("web_search")).isEmpty();
    }

    @Test
    void installsDefaultAndConfiguredCapabilitiesOnExistingHost() {
        ReActAgent host = new ReActAgent(AgentCard.builder().name("suite-test").build());

        LoopForestSuite.Installation installed = LoopForestSuite.builder()
                .searchBackend(LoopForestSuite.BuiltinSearchBackend.WIKIPEDIA)
                .executor((input, goal) -> "done")
                .contract(new VetoContract(Map.of("write_report", Set.of("summary")))).budget(2, 3, 0)
                .contextBudget(true).continuation(true)
                .completionGate("verify_report", "valid", "out/report.json")
                .build().install(host);

        assertThat(installed.graph().vetoRail()).isNotNull();
        assertThat(installed.budget()).isNotNull();
        assertThat(installed.tokenGovernor()).isNotNull();
        assertThat(installed.continuation()).isNotNull();
        assertThat(installed.completionGate()).isNotNull();
        assertThat(host.getAbilityManager().get("fork_subtask")).isPresent();
        assertThat(host.getAbilityManager().get("web_search")).isPresent();
        assertThat(Runner.resourceMgr().getTool("web_search"))
                .isInstanceOf(WikipediaSearchTool.class);
        installed.uninstall();
        assertThat(host.getAbilityManager().get("web_search")).isEmpty();
    }

    @Test
    void canDisableBuiltinToolsIndependently() {
        ReActAgent host = new ReActAgent(AgentCard.builder().name("suite-no-builtins").build());

        LoopForestSuite.Installation installed = LoopForestSuite.builder()
                .withoutBuiltinTools().build().install(host);

        assertThat(host.getAbilityManager().get("web_search")).isEmpty();
        assertThat(host.getAbilityManager().get("fork_subtask")).isEmpty();
        assertThat(installed.graph().forkTool()).isNull();
    }

    @Test
    void rejectsImplicitSearchBackend() {
        ReActAgent host = new ReActAgent(AgentCard.builder().name("suite-no-backend").build());
        assertThatThrownBy(() -> LoopForestSuite.builder().searchEnabled(true).build().install(host))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("explicit search backend");
    }

    @Test
    void rejectsMissingWriteToolBeforeInstallingAnything() {
        ReActAgent host = new ReActAgent(AgentCard.builder().name("suite-missing-write").build());
        var contract = GoalContract.builder()
                .taskLabel("task").artifactPath("out/report.json").requiredFields(List.of("a.b"))
                .build();
        assertThatThrownBy(() -> LoopForestSuite.builder().goalContract(contract).build().install(host))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("write_artifact");
        assertThat(host.getAbilityManager().get("fork_subtask")).isEmpty();
    }

    @Test
    void acceptsWriteToolProvidedByExtraTool() {
        ReActAgent host = new ReActAgent(AgentCard.builder().name("suite-extra-write").build());
        ForkTool writeTool = new ForkTool("write_artifact", "Write artifact", (input, goal) -> "done");
        GoalContract contract = GoalContract.builder().taskLabel("task")
                .artifactPath("out/report.json").requiredFields(List.of("a.b")).build();

        try (LoopForestSuite.Installation installed = LoopForestSuite.builder()
                .withoutBuiltinTools().extraTool(writeTool).goalContract(contract).build().install(host)) {
            assertThat(host.getAbilityManager().get("write_artifact")).isPresent();
            assertThat(Runner.resourceMgr().getTool("write_artifact")).isSameAs(writeTool);
            assertThat(installed.reAnchor()).isNotNull();
        }
        assertThat(Runner.resourceMgr().getTool("write_artifact")).isNull();
    }

    @Test
    void rejectsSecondInstallationOnSameHost() {
        ReActAgent host = new ReActAgent(AgentCard.builder().name("suite-duplicate-host").build());
        LoopForestSuite suite = LoopForestSuite.builder().withoutBuiltinTools().build();

        try (LoopForestSuite.Installation installed = suite.install(host)) {
            assertThatThrownBy(() -> suite.install(host))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already installed on host");
        }
    }

    @Test
    void repeatedUninstallAndCloseAreIdempotent() {
        ReActAgent host = new ReActAgent(AgentCard.builder().name("suite-repeat-close").build());
        ForkTool tool = new ForkTool("suite-repeat-tool", "Repeat tool", (input, goal) -> "done");
        LoopForestSuite suite = LoopForestSuite.builder().withoutBuiltinTools().extraTool(tool).build();
        LoopForestSuite.Installation installed = suite.install(host);

        installed.close();
        installed.uninstall();
        installed.close();
        assertThat(host.getAbilityManager().get("suite-repeat-tool")).isEmpty();
        assertThat(Runner.resourceMgr().getTool("suite-repeat-tool")).isNull();

        try (LoopForestSuite.Installation reinstalled = suite.install(host)) {
            assertThat(host.getAbilityManager().get("suite-repeat-tool")).isPresent();
        }
    }

    @Test
    void rollsBackToolsWhenInstallationFailsPartwayThrough() {
        ReActAgent host = spy(new ReActAgent(AgentCard.builder().name("suite-rollback").build()));
        ForkTool first = new ForkTool("suite-rollback-tool", "Rollback tool", (input, goal) -> "done");
        ForkTool duplicate = new ForkTool("suite-rollback-tool", "Rollback tool", (input, goal) -> "done");

        assertThatThrownBy(() -> LoopForestSuite.builder().withoutBuiltinTools()
                .extraTool(first).extraTool(duplicate).build().install(host))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("suite-rollback-tool");
        assertThat(host.getAbilityManager().get("suite-rollback-tool")).isEmpty();
        assertThat(Runner.resourceMgr().getTool("suite-rollback-tool")).isNull();
        ArgumentCaptor<AgentRail> registeredRail = ArgumentCaptor.forClass(AgentRail.class);
        verify(host).registerRail(registeredRail.capture());
        verify(host).unregisterRail(registeredRail.getValue());

        try (LoopForestSuite.Installation installed = LoopForestSuite.builder()
                .withoutBuiltinTools().extraTool(first).build().install(host)) {
            assertThat(host.getAbilityManager().get("suite-rollback-tool")).isPresent();
        }
    }

    @Test
    void forkToolUsesSubGoalAsFallbackInputAndNormalizesNullResult() {
        AtomicReference<String> input = new AtomicReference<>();
        AtomicReference<String> goal = new AtomicReference<>();
        ForkTool tool = new ForkTool("fork", "Fork", (userInput, subGoal) -> {
            input.set(userInput);
            goal.set(subGoal);
            return null;
        });

        assertThat(tool.invoke(Map.of("sub_goal", "inspect branch"), Map.of()))
                .isEqualTo(Map.of("status", "completed", "result", ""));
        assertThat(input).hasValue("inspect branch");
        assertThat(goal).hasValue("inspect branch");
    }
}
/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.AgentSkillRoots;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.SkillInvocationGuard;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.SkillRefreshGate;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.LocalSkillManifest;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.LocalSkillRecord;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.PublishedSkillSnapshot;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillHubLifecycleCoordinator;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncService;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubConfig;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubProvider;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/** Compatibility facade tests. Sync and refresh behavior are exercised by their own suites. */
class SkillHubManagerTest {
    private final SkillHubLifecycleCoordinator lifecycle = mock(SkillHubLifecycleCoordinator.class);
    private final SkillSyncService sync = mock(SkillSyncService.class);
    private final SkillRefreshGate gate = mock(SkillRefreshGate.class);
    private final SkillHubManager manager = new SkillHubManager(lifecycle, sync, gate);

    @BeforeEach
    void directoryUsage() {
        when(sync.acquireUsage(ArgumentMatchers.any())).thenAnswer(call -> (AutoCloseable) () -> {
        });
    }

    @Test
    void lifecycleRemainsTheOnlyStartupAndShutdownOwner() {
        manager.start();
        manager.stop();

        var order = inOrder(lifecycle);
        order.verify(lifecycle).start();
        order.verify(lifecycle).stop();
        verifyNoInteractions(sync, gate);
        assertThat(manager.syncService()).isSameAs(sync);
    }

    @Test
    void lifecycleInitializationFailureIsPreserved() {
        var failure = new IllegalStateException("initialization failed");
        doThrow(failure).when(lifecycle).start();

        assertThatThrownBy(manager::start).isSameAs(failure);
        verifyNoInteractions(sync, gate);
    }

    @Test
    void unavailableSkillsRejectRegistrationBeforeTouchingAnAgent() {
        when(sync.skillsAvailable()).thenReturn(false);

        assertThatThrownBy(() -> manager.register(mock(BaseAgent.class))).isInstanceOf(SkillsNotReadyException.class)
                .hasMessageContaining("not ready");
        verifyNoInteractions(gate);
    }

    @Test
    void registrationCanReuseTheHandlersActiveAgentContext(@TempDir Path root) {
        BaseAgent agent = mock(BaseAgent.class);
        when(sync.skillsAvailable()).thenReturn(true);
        when(sync.publishedSnapshot()).thenReturn(snapshot(root));
        when(gate.roots(agent)).thenReturn(new AgentSkillRoots());
        var outer = new SkillInvocationGuard();
        try (var usage = outer.begin(agent)) {
            Assertions
                    .assertTimeoutPreemptively(
                    Duration.ofSeconds(2), () -> manager.register(agent, usage.context()));
        }
        verify(gate)
                .refreshAndVerify(
                ArgumentMatchers.eq(agent), ArgumentMatchers.any(),
                ArgumentMatchers.any());
        verify(sync, Mockito.never()).acquireUsage(ArgumentMatchers.any());
    }

    @Test
    void registrationUsesThePublishedSnapshotAndCompleteRootSet(@TempDir Path root) {
        BaseAgent agent = mock(BaseAgent.class);
        AgentSkillRoots roots = new AgentSkillRoots();
        PublishedSkillSnapshot snapshot = snapshot(root);
        when(sync.skillsAvailable()).thenReturn(true);
        when(sync.publishedSnapshot()).thenReturn(snapshot);
        when(gate.roots(agent)).thenReturn(roots);

        manager.register(agent);

        verify(gate).refreshAndVerify(agent, snapshot, roots);
    }

    @Test
    void deepAgentRegistrationUsesItsUnderlyingBaseAgent(@TempDir Path root) {
        DeepAgent deep = mock(DeepAgent.class);
        ReActAgent base = mock(ReActAgent.class);
        AgentSkillRoots roots = new AgentSkillRoots();
        PublishedSkillSnapshot snapshot = snapshot(root);
        when(deep.getAgent()).thenReturn(base);
        when(sync.skillsAvailable()).thenReturn(true);
        when(sync.publishedSnapshot()).thenReturn(snapshot);
        when(gate.roots(base)).thenReturn(roots);

        manager.register(deep);

        verify(gate).refreshAndVerify(base, snapshot, roots);
    }

    @Test
    void reregistrationInvalidatesBusinessRootsBeforeRefreshing(@TempDir Path root) {
        BaseAgent agent = mock(BaseAgent.class);
        AgentSkillRoots roots = new AgentSkillRoots();
        PublishedSkillSnapshot snapshot = snapshot(root);
        when(sync.skillsAvailable()).thenReturn(true);
        when(sync.publishedSnapshot()).thenReturn(snapshot);
        when(gate.roots(agent)).thenReturn(roots);

        manager.reregister(agent);

        var order = inOrder(gate);
        order.verify(gate).markBusinessRootsDirty(agent);
        order.verify(gate).roots(agent);
        order.verify(gate).refreshAndVerify(agent, snapshot, roots);
    }

    @Test
    void refreshVerificationFailureRemainsVisibleToTheRequest(@TempDir Path root) {
        BaseAgent agent = mock(BaseAgent.class);
        AgentSkillRoots roots = new AgentSkillRoots();
        PublishedSkillSnapshot snapshot = snapshot(root);
        when(sync.skillsAvailable()).thenReturn(true);
        when(sync.publishedSnapshot()).thenReturn(snapshot);
        when(gate.roots(agent)).thenReturn(roots);
        doThrow(new IllegalStateException("Skill registry verification" + " failed")).when(gate)
                .refreshAndVerify(agent, snapshot, roots);

        assertThatThrownBy(() -> manager.register(agent)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("verification failed");
    }

    @Test
    void nonAgentCallersAreIgnoredOnceSkillsAreReady() {
        when(sync.skillsAvailable()).thenReturn(true);

        assertThatCode(() -> manager.register(new Object())).doesNotThrowAnyException();
        verifyNoInteractions(gate);
    }

    @Test
    void compatibilityViewsComeFromThePublishedManifest(@TempDir Path root) {
        when(sync.publishedSnapshot()).thenReturn(snapshot(root));
        when(sync.initialTargetSatisfied()).thenReturn(true);

        assertThat(manager.getVerifiedSkillPaths()).containsExactly(root.resolve("managed-a"));
        assertThat(manager.getRegisteredList()).containsExactly(root.resolve("managed-a"));
        assertThat(manager.isBackgroundRetryActiveForTest()).isFalse();
    }

    @Test
    void legacyConstructorRejectsProvidersOtherThanOpenJiuwen() {
        assertThatThrownBy(() -> new SkillHubManager(mock(SkillHubProvider.class), new SkillHubInstaller(),
                mock(SkillHubConfig.class), ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requires the openjiuwen SkillHubProvider implementation");
    }

    private static PublishedSkillSnapshot snapshot(Path root) {
        LocalSkillRecord record = new LocalSkillRecord(
                "test", "remote-a", "managed-a", "a", "managed-a", "Skill A", "Description A", "1", "a".repeat(64),
                "b".repeat(64), 1L, "now", "HUB");
        return new PublishedSkillSnapshot(
                new LocalSkillManifest(1, "test", 1, "commit", 1, "c".repeat(64), List.of(record)), root);
    }
}

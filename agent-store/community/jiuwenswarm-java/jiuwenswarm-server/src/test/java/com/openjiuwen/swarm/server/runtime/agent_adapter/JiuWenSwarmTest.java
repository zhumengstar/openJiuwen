/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Smoke tests for the migrated {@link JiuWenSwarm} class. The
 * class body is now translated; tests cover the constant, the
 * default state, the deferred wiring helpers, and the
 * createInstance + cleanup round-trip.
 */
class JiuWenSwarmTest {

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void streamQueueMaxSizeMatchesPython() {
            assertThat(JiuWenSwarm.STREAM_QUEUE_MAXSIZE).isEqualTo(64);
        }
    }

    @Nested
    @DisplayName("state")
    class State {

        @Test
        void defaultConstructorLeavesAdapterNull() {
            JiuWenSwarm j = new JiuWenSwarm();
            assertThat(j.adapter).isNull();
            assertThat(j.sdkName).isNull();
            assertThat(j.skillManager).isNull();
            assertThat(j.sessionManager).isNull();
            assertThat(j.skilldevService).isNull();
        }
    }

    @Nested
    @DisplayName("createInstance")
    class CreateInstance {

        @Test
        void invalidModelConfigurationFailsInsteadOfPretendingToStart() {
            CompletableFuture<Void> f = new JiuWenSwarm().createInstance(
                    Map.of(), "agent", null);
            assertThatThrownBy(f::join)
                    .isInstanceOf(java.util.concurrent.CompletionException.class)
                    .hasCauseInstanceOf(AgentAdapterException.class)
                    .hasMessageContaining("Deep adapter initialization failed");
        }

        @Test
        void switchesConcreteAdapterWhenWorkModeChanges() {
            JiuWenSwarm j = new JiuWenSwarm();
            AgentAdapter deep = j.ensureAdapter("agent");
            AgentAdapter code = j.ensureAdapter("code");
            assertThat(deep).isInstanceOf(JiuWenSwarmDeepAdapter.class)
                    .isNotInstanceOf(JiuwenSwarmCodeAdapter.class);
            assertThat(code).isInstanceOf(JiuwenSwarmCodeAdapter.class).isNotSameAs(deep);
            assertThat(j.adapterMode).isEqualTo("code");
            j.cleanup().join();
        }

        @Test
        void ensureInstanceFailsWhenNoModelConfigurationCanInitializeAnAgent() {
            JiuWenSwarm swarm = new JiuWenSwarm();
            assertThatThrownBy(() -> swarm.ensureInstance().join())
                    .isInstanceOf(java.util.concurrent.CompletionException.class)
                    .hasCauseInstanceOf(AgentAdapterException.class)
                    .hasMessageContaining("Deep adapter initialization failed");
            assertThat(swarm.getInstance()).isNull();
            swarm.cleanup().join();
        }
    }

    @Nested
    @DisplayName("live session runtime")
    class LiveSessionRuntime {

        @Test
        void hasSessionRuntimeFalseForNull() {
            assertThat(new JiuWenSwarm().hasSessionRuntime(null)).isFalse();
        }

        @Test
        void cleanupSessionRuntimeReturnsFalseForNull() throws Exception {
            Boolean removed = new JiuWenSwarm().cleanupSessionRuntime(null).get();
            assertThat(removed).isFalse();
        }

        @Test
        void ensureLiveSessionInstanceDoesNotReturnAnUninitializedAdapter() {
            JiuWenSwarm swarm = new JiuWenSwarm();
            assertThatThrownBy(() -> swarm.ensureLiveSessionInstance("sess-1").join())
                    .isInstanceOf(java.util.concurrent.CompletionException.class)
                    .hasCauseInstanceOf(AgentAdapterException.class);
            assertThat(swarm.hasSessionRuntime("sess-1")).isFalse();
            swarm.cleanup().join();
        }
    }

    @Nested
    @DisplayName("cleanup")
    class Cleanup {

        @Test
        void cleanupClearsLiveRuntimes() throws Exception {
            JiuWenSwarm j = new JiuWenSwarm();
            j.liveSessionRuntimes.put("sess-2", new Object());
            j.cleanup().get();
            assertThat(j.hasSessionRuntime("sess-2")).isFalse();
        }

        @Test
        void cleanupResetsAdapterAndSdkName() throws Exception {
            JiuWenSwarm j = new JiuWenSwarm();
            j.cleanup().get();
            assertThat(j.adapter).isNull();
            assertThat(j.sdkName).isNull();
        }
    }

    @Nested
    @DisplayName("deferred wiring")
    class DeferredWiring {

        @Test
        void prepareSkillLibraryDoesNotThrow() {
            // Skill library ownership belongs to Phase 5; preparation remains
            // a safe compatibility hook until that typed service is injected.
            new JiuWenSwarm().prepareSkillLibrary();
        }

        @Test
        void getSkilldevServiceReturnsNullOnFirstCall() {
            assertThat(new JiuWenSwarm().getSkilldevService()).isNull();
        }

        @Test
        void getSkilldevServiceReturnsNullAgain() {
            // Two consecutive calls should not fabricate an instance
            // until the workspace path is wired into SkillDevDeps.
            JiuWenSwarm j = new JiuWenSwarm();
            assertThat(j.getSkilldevService()).isNull();
            assertThat(j.getSkilldevService()).isNull();
        }
    }
}

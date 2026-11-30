/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.runtime.agent;

import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class PooledCoreRunnerLifecycleTest {
    @Test
    void processOwnerOutlivesIndividualEntriesAndGenerations() {
        try (var runner = mockStatic(Runner.class)) {
            var registrar = mock(ExternalSvcAdapterRegistrar.class);
            var owner = new PooledCoreRunnerLifecycle(registrar);
            DeepAgent first = mock(DeepAgent.class);
            DeepAgent second = mock(DeepAgent.class);
            var firstHandler = new HistoryAwareCoreAgentHandler(first, owner);
            firstHandler.start();
            var secondHandler = new HistoryAwareCoreAgentHandler(second, owner);
            secondHandler.start();
            firstHandler.stop();
            firstHandler.stop();
            verify(first, times(1)).close();
            verify(second, never()).close();
            runner.verify(Runner::start, times(1));
            runner.verify(Runner::stop, never());
            verify(registrar, times(1)).registerToRunner();
            secondHandler.stop();
            runner.verify(Runner::stop, never());
            owner.close();
            owner.close();
            runner.verify(Runner::stop, times(1));
            assertThatThrownBy(() -> owner.attach(firstHandler)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void modelLessServerDoesNotStartRunnerAndDuplicateBindingIsRejected() {
        try (var runner = mockStatic(Runner.class)) {
            var unused = new PooledCoreRunnerLifecycle(ExternalSvcAdapterRegistrar.noop());
            unused.close();
            runner.verifyNoInteractions();
            try (var owner = new PooledCoreRunnerLifecycle(ExternalSvcAdapterRegistrar.noop())) {
                var handler = new HistoryAwareCoreAgentHandler(mock(DeepAgent.class), owner);
                assertThatThrownBy(() -> owner.attach(handler)).isInstanceOf(IllegalStateException.class);
                handler.stop();
            }
        }
    }
}

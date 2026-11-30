/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;

/**
 * Verifies bounded business waits without promising transport cancellation.
 *
 * @since 0.1.0
 */
@Timeout(5)
class ModelCallsTest {
    @Test
    void deadlineCancelsReturnedFutureWithoutAssumingTransportStopped() {
        var transport = new CompletableFuture<AssistantMessage>();
        var result = transport.thenApply(message -> message);
        Model model = modelReturning(result);

        assertThatThrownBy(() -> ModelCalls.invoke(model, List.of(new UserMessage("classify")),
                32, Duration.ofMillis(10))).isInstanceOf(TimeoutException.class);

        assertThat(result).isCancelled();
        assertThat(transport).isNotDone();
        transport.complete(new AssistantMessage("late response"));
        assertThat(result).isCancelled();
    }

    @Test
    void preservesOriginalProviderFailureAndInterruption() {
        for (Exception failure : List.of(new IllegalArgumentException("invalid"), new InterruptedException("stop"))) {
            Model model = modelReturning(CompletableFuture.failedFuture(failure));
            assertThatThrownBy(() -> ModelCalls.invoke(model, List.of(new UserMessage("classify")),
                    32, Duration.ofSeconds(1))).isSameAs(failure);
        }
    }

    @Test
    void preservesProviderErrors() {
        var failure = new AssertionError("provider failure");
        Model model = modelReturning(CompletableFuture.failedFuture(failure));
        assertThatThrownBy(() -> ModelCalls.invoke(model, List.of(new UserMessage("classify")),
                32, Duration.ofSeconds(1))).isSameAs(failure);
    }

    private static Model modelReturning(CompletableFuture<AssistantMessage> result) {
        Model model = mock(Model.class);
        when(model.invoke(anyList(), any(ModelInvokeOptions.class))).thenReturn(result);
        return model;
    }
}

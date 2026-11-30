/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;

import com.openjiuwen.core.session.AgentSessionApi;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 验证 OperationCompletionPublisher 的行为与回归场景。
 *
 * @since 0.1.0
 */
class OperationCompletionPublisherTest {
    @Test
    void snapshotAndConsumerFailuresAreIsolatedWithoutRetryingTheFactory() {
        var observed = new ArrayList<OperationCompletion>();
        var calls = new AtomicInteger();
        var publisher = new OperationCompletionPublisher(List.of(
                (event, context) -> event.metadata().clear(), (event, context) -> observed.add(event)));
        publisher.publish(() -> {
            calls.incrementAndGet();
            return new OperationCompletion(new OperationCompletion.Identity("execution", "invocation", null, "task"),
                    new OperationCompletion.Operation("capability", OperationCompletion.Source.DIRECT_A2A),
                    new OperationCompletion.Result(OperationCompletion.ExecutionStatus.SUCCEEDED, "plain answer",
                            Map.of()),
                    Map.of("tenant", "one"));
        }, this::context);
        assertThat(calls).hasValue(1);
        assertThat(observed).hasSize(1);
        assertThat(observed.get(0).result().output()).isEqualTo("plain answer");
        assertThatCode(() -> publisher.publish(() -> {
            throw new IllegalArgumentException("cannot snapshot");
        },
                this::context))
                .doesNotThrowAnyException();
        assertThat(observed).hasSize(1);
    }

    @Test
    void contextFailureDoesNotNotifyOrChangeExecution() {
        var calls = new AtomicInteger();
        var publisher = new OperationCompletionPublisher(List.of((event, context) -> calls.incrementAndGet()));
        assertThatCode(() -> publisher.publish(() -> new OperationCompletion(
                new OperationCompletion.Identity("execution", "invocation", null, "task"),
                new OperationCompletion.Operation("capability", OperationCompletion.Source.DIRECT_A2A),
                new OperationCompletion.Result(OperationCompletion.ExecutionStatus.SUCCEEDED, "answer", Map.of()),
                        Map.of()),
                () -> {
                    throw new IllegalStateException("context unavailable");
                })).doesNotThrowAnyException();
        assertThat(calls).hasValue(0);
    }

    @Test
    void unusedPublisherDoesNotReadOutputsOrMetadata() {
        new OperationCompletionPublisher(List.of()).publish(() -> {
            throw new AssertionError("must not build an unused snapshot");
        }, () -> {
            throw new AssertionError("must not build an unused context");
        });
    }

    private OperationCompletionContext context() {
        return new OperationCompletionContext(mock(AgentSessionApi.class), "query");
    }
}

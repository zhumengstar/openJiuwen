/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.toolguardrail.audit.GuardrailDecision;
import com.openjiuwen.agents.toolguardrail.audit.GuardrailDecisionRecord;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 审计记录的加工时机、异步投递与失败隔离。
 *
 * @since 0.1.1
 */
class GuardrailAuditDispatcherTest {
    private final List<RuntimeGuardrailAuditRecord> written = new CopyOnWriteArrayList<>();

    private final CountDownLatch delivered = new CountDownLatch(1);

    private final GuardrailAuditSink collecting = record -> {
        written.add(record);
        delivered.countDown();
    };

    private void awaitDelivery() throws InterruptedException {
        assertThat(delivered.await(2, TimeUnit.SECONDS)).as("record delivered").isTrue();
    }

    @Test
    void identityIsReadOnTheCallingThreadNotTheDeliveryThread() throws InterruptedException {
        // 五元组存在线程本地上下文里：先入队、投递线程再补必然取到空值，这正是改造前的行为。
        AtomicReference<String> resolvedOn = new AtomicReference<>();
        GuardrailAuditIdentity identity = () -> {
            resolvedOn.set(Thread.currentThread().getName());
            return new GuardrailAuditIdentity.Fields("t1", "trace1", "", "", "", "conv1");
        };

        try (GuardrailAuditDispatcher dispatcher = new GuardrailAuditDispatcher(identity, collecting)) {
            dispatcher.onDecision(decision(GuardrailDecision.ALLOW));

            assertThat(resolvedOn.get()).isEqualTo(Thread.currentThread().getName());
            awaitDelivery();
            assertThat(written).singleElement().satisfies(record -> {
                assertThat(record.tenantId()).isEqualTo("t1");
                assertThat(record.traceId()).isEqualTo("trace1");
                assertThat(record.conversationId()).isEqualTo("conv1");
                assertThat(record.decision().getDecision()).isEqualTo(GuardrailDecision.ALLOW);
            });
        }
    }

    @Test
    void anIdentityFailureDegradesTheRecordInsteadOfDroppingIt() throws InterruptedException {
        GuardrailAuditIdentity broken = () -> {
            throw new IllegalStateException("no context here");
        };

        try (GuardrailAuditDispatcher dispatcher = new GuardrailAuditDispatcher(broken, collecting)) {
            dispatcher.onDecision(decision(GuardrailDecision.DENY));

            awaitDelivery();
            assertThat(written).singleElement().satisfies(record -> {
                assertThat(record.tenantId()).isEmpty();
                assertThat(record.decision().getDecision()).isEqualTo(GuardrailDecision.DENY);
            });
        }
    }

    @Test
    void aFailingSinkNeverReachesTheCaller() {
        GuardrailAuditSink failing = record -> {
            throw new IllegalStateException("sink is down");
        };

        try (GuardrailAuditDispatcher dispatcher = new GuardrailAuditDispatcher(
                () -> GuardrailAuditIdentity.Fields.EMPTY, failing)) {
            dispatcher.onDecision(decision(GuardrailDecision.ASK));
        }
        // 没有异常逃逸即为通过：审计问题不得改变决策或中断执行。
    }

    @Test
    void recordsAreDiscardedRatherThanBlockingOnceTheDispatcherIsClosed() {
        GuardrailAuditDispatcher dispatcher = new GuardrailAuditDispatcher(
                () -> GuardrailAuditIdentity.Fields.EMPTY, collecting);
        dispatcher.close();

        dispatcher.onDecision(decision(GuardrailDecision.SHORT_CIRCUIT_DENY));
        // 关闭后入队被拒：丢一条审计也不能拖住工具调用。
    }

    private static GuardrailDecisionRecord decision(GuardrailDecision value) {
        return new GuardrailDecisionRecord(value, "bash", "call-1", "deny_rm", System.currentTimeMillis());
    }
}

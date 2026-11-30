/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.moaagent.agent.routing.policy.DefaultRequestRoutingPolicy;
import com.moaagent.agent.routing.policy.RequestRoutingPolicy;
import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.routing.cardinality.TaskCardinality;
import com.moaagent.support.IntentTestSession;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 验证请求级路由分析的结果复用、失败缓存及按需调用。
 *
 * @since 0.1.0
 */
class RoutingServicesTest {
    private final CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
    private final List<CandidateCard> candidates = pack.cards().subList(0, 2);
    private final IntentTestSession session = new IntentTestSession("routing-services");
    private final DefaultRequestRoutingPolicy fallback = new DefaultRequestRoutingPolicy();

    @Test
    void businessAndDefaultPoliciesShareEveryAnalysisWithinOneRequest() {
        var recognitionCalls = new AtomicInteger();
        var cardinalityCalls = new AtomicInteger();
        var arbitrationCalls = new AtomicInteger();
        var components = new IntentRouter.Services((input, current) -> {
            recognitionCalls.incrementAndGet();
            assertThat(current).isSameAs(session);
            assertThat(input.query()).isEqualTo("办理业务");
            return candidates;
        }, input -> {
            cardinalityCalls.incrementAndGet();
            return TaskCardinality.SINGLE;
        }, (input, values) -> {
            arbitrationCalls.incrementAndGet();
            return List.of(2);
        });
        RequestRoutingPolicy policy = (request, services) -> {
            assertThat(services.recognizedCandidates()).containsExactlyElementsOf(candidates);
            assertThat(services.recognizedCandidates()).isSameAs(services.recognizedCandidates());
            var first = fallback.route(request, services);
            assertThat(services.taskCardinality()).isEqualTo(TaskCardinality.SINGLE);
            assertThat(services.analyze()).isSameAs(services.analyze());
            assertThat(fallback.route(request, services)).isEqualTo(first);
            return first;
        };
        try (var router = router(components, policy)) {
            assertThat(router.route("办理业务", "", session).candidates()).containsExactly(candidates.get(1));
            assertThat(recognitionCalls).hasValue(1);
            assertThat(cardinalityCalls).hasValue(1);
            assertThat(arbitrationCalls).hasValue(1);
            router.route("办理业务", "", session);
            assertThat(recognitionCalls).hasValue(2);
            assertThat(cardinalityCalls).hasValue(2);
            assertThat(arbitrationCalls).hasValue(2);
        }
    }

    @Test
    void directBusinessReplyDoesNotStartUnusedAnalysis() {
        var recognitionCalls = new AtomicInteger();
        var unusedCalls = new AtomicInteger();
        var components = new IntentRouter.Services((input, current) -> {
            recognitionCalls.incrementAndGet();
            return List.of();
        }, input -> {
            unusedCalls.incrementAndGet();
            return TaskCardinality.UNKNOWN;
        }, (input, values) -> {
            unusedCalls.incrementAndGet();
            return List.of();
        });
        try (var router = router(components, (request, services) -> {
            assertThat(services.recognizedCandidates()).isEmpty();
            return IntentRouter.Decision.reply("业务回复", java.util.Map.of(), "business_reply");
        })) {
            assertThat(router.route("不好", "", session).answer()).isEqualTo("业务回复");
        }
        assertThat(recognitionCalls).hasValue(1);
        assertThat(unusedCalls).hasValue(0);
    }

    @Test
    void failedRecognitionIsNotRetriedByDefaultPolicy() {
        var calls = new AtomicInteger();
        var components = new IntentRouter.Services((input, current) -> {
            calls.incrementAndGet();
            throw new IllegalStateException("unavailable");
        }, input -> TaskCardinality.SINGLE, (input, values) -> List.of(1));
        try (var router = router(components, (request, services) -> {
            assertThatThrownBy(services::recognizedCandidates).isInstanceOf(RoutingServices.Failure.class);
            assertThatThrownBy(services::recognizedCandidates).isInstanceOf(RoutingServices.Failure.class);
            return fallback.route(request, services);
        })) {
            assertThat(router.route("业务", "", session).reason()).isEqualTo("analysis_unavailable");
        }
        assertThat(calls).hasValue(1);
    }

    @Test
    void invalidArbitrationIsCachedWithoutRestoringExecutionEligibility() {
        var calls = new AtomicInteger();
        var components = new IntentRouter.Services((input, current) -> candidates, input -> TaskCardinality.SINGLE,
                (input, values) -> {
                    calls.incrementAndGet();
                    return List.of(0);
                });
        try (var router = router(components, (request, services) -> {
            var first = fallback.route(request, services);
            assertThat(fallback.route(request, services)).isEqualTo(first);
            return first;
        })) {
            var decision = router.route("业务", "", session);
            assertThat(decision.reason()).isEqualTo("arbitration_unavailable");
            assertThat(decision.candidates()).containsExactlyElementsOf(candidates);
        }
        assertThat(calls).hasValue(1);
    }

    @Test
    void suppliedRecognitionAndCardinalityReadBeforeDefaultAreReused() {
        var recognitionCalls = new AtomicInteger();
        var cardinalityCalls = new AtomicInteger();
        var components = new IntentRouter.Services((input, current) -> {
            recognitionCalls.incrementAndGet();
            return List.of();
        }, input -> {
            cardinalityCalls.incrementAndGet();
            return TaskCardinality.MULTIPLE;
        }, (input, values) -> List.of());
        try (var router = router(components, (request, services) -> {
            assertThat(services.taskCardinality()).isEqualTo(TaskCardinality.MULTIPLE);
            return fallback.route(request, services);
        })) {
            var decision = router.route("两个任务", "", session, candidates);
            assertThat(decision.reason()).isEqualTo("MULTIPLE");
            assertThat(decision.candidates()).containsExactlyElementsOf(candidates);
        }
        assertThat(recognitionCalls).hasValue(0);
        assertThat(cardinalityCalls).hasValue(1);
    }

    @Test
    void timeoutIsCachedAndCancelsRecognition() throws Exception {
        var calls = new AtomicInteger();
        var interrupted = new CountDownLatch(1);
        var components = new IntentRouter.Services((input, current) -> {
            calls.incrementAndGet();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException exception) {
                interrupted.countDown();
            }
            return candidates;
        }, input -> TaskCardinality.SINGLE, (input, values) -> List.of(1));
        try (var router = new IntentRouter(components, pack, Duration.ofMillis(100), Duration.ofSeconds(1),
                ProgressNarrationCoordinator.disabled(), (request, services) -> {
                    assertThatThrownBy(services::recognizedCandidates).isInstanceOf(RoutingServices.Failure.class);
                    return fallback.route(request, services);
                })) {
            assertThat(router.route("业务", "", session).action()).isEqualTo(IntentRouter.Action.BLOCKED);
        }
        assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(calls).hasValue(1);
    }

    @Test
    void uniqueExplicitIntentSkipsBusinessPolicyAndAllAnalysis() {
        var calls = new AtomicInteger();
        var components = new IntentRouter.Services((input, current) -> {
            calls.incrementAndGet();
            return candidates;
        }, input -> TaskCardinality.SINGLE, (input, values) -> List.of(1));
        try (var router = router(components, (request, services) -> {
            calls.incrementAndGet();
            return fallback.route(request, services);
        })) {
            assertThat(router.route("业务", candidates.get(0).id(), session).reason()).isEqualTo("explicit_single");
        }
        assertThat(calls).hasValue(0);
    }

    private IntentRouter router(IntentRouter.Services components, RequestRoutingPolicy policy) {
        return new IntentRouter(components, pack, Duration.ofSeconds(2), Duration.ofSeconds(2),
                ProgressNarrationCoordinator.disabled(), policy);
    }
}

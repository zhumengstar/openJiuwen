/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.routing.arbitration.IntentArbitration;
import com.moaagent.agent.routing.cardinality.TaskCardinality;
import com.moaagent.agent.routing.cardinality.TaskCardinalityAnalysis;
import com.moaagent.agent.routing.recognition.IntentRecognition;
import com.moaagent.agent.routing.selection.CandidateChoices;
import com.moaagent.support.IntentTestSession;
import com.openjiuwen.core.session.AgentSessionApi;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 验证 IntentRouter 的行为及回归场景。
 *
 * @since 0.1.0
 */
class IntentRouterTest {
    private final CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
    private final AgentSessionApi session = new IntentTestSession("routing");

    @Test
    void explicitIntentDoesNotCallEitherService() {
        AtomicInteger calls = new AtomicInteger();
        try (IntentRouter router = new IntentRouter(recall(calls, List.of()), cardinality(calls, TaskCardinality
                .UNKNOWN),
                pack, Duration.ofSeconds(1))) {
            var decision = router.route("查容量", "cap.workspace.capacity.query", session);
            assertThat(decision.fast()).isTrue();
            assertThat(decision.reason()).isEqualTo("explicit_single");
            assertThat(calls).hasValue(0);
        }
    }

    @Test
    void inScopeUnknownIntentKeepsAdapterAndSkipsAnalysis() {
        AtomicInteger calls = new AtomicInteger();
        CandidateCard source = pack.cards().stream().filter(card -> "cap.workspace.capacity.query".equals(card.id()))
                .findFirst().orElseThrow();
        try (IntentRouter router = new IntentRouter(recall(calls, List.of()), cardinality(calls, TaskCardinality
                .UNKNOWN), pack,
                Duration.ofSeconds(1))) {
            CandidateCard known = router.inScopeCandidate(source, "现场会议取消");
            assertThat(known.id()).isEqualTo("cap.conference.cancel");
            CandidateCard unknown = router.inScopeCandidate(source, "领域内新细化意图");
            assertThat(unknown.adapter()).isEqualTo(source.adapter());
            assertThat(unknown.intent()).isEqualTo("领域内新细化意图");
            assertThat(unknown.risk()).isEqualTo(CandidateCard.Risk.HIGH);
            assertThat(unknown.resource()).isNull();
            assertThat(unknown.id()).isNotEqualTo(source.id());
            assertThat(router.inScopeCandidate(source, "领域内新细化意图")).isEqualTo(unknown);
            CandidateCard otherDomainName = router.inScopeCandidate(source, "快速分配工时");
            assertThat(otherDomainName.adapter()).isEqualTo(source.adapter());
            assertThat(otherDomainName.intent()).isEqualTo("快速分配工时");
            assertThat(calls).hasValue(0);
        }
    }

    @Test
    void intentAndCardinalityStartConcurrentlyAndReceiveOriginalSession() {
        CountDownLatch started = new CountDownLatch(2);
        Runnable awaitBoth = () -> {
                started.countDown();
                try {
                    assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException exception) {
                    throw new IllegalStateException(exception);
                }
        };
        IntentRecognition recall = (query, current) -> {
            assertThat(current).isSameAs(session);
            awaitBoth.run();
            return java.util.List.copyOf(List.of(pack.cards().get(0)));
        };
        TaskCardinalityAnalysis count = query -> {
            awaitBoth.run();
            return TaskCardinality.SINGLE;
        };
        try (IntentRouter router = new IntentRouter(recall, count, pack, Duration.ofSeconds(3))) {
            assertThat(router.route("查容量", "", session).fast()).isTrue();
        }
    }

    @Test
    void ambiguityMultipleTasksAndUnknownCardinalityNeverTakeFastPath() {
        for (var cardinality : TaskCardinality.values()) {
            for (List<CandidateCard> candidates : List.of(List.<CandidateCard>of(), pack.cards().subList(0, 1),
                    pack.cards().subList(0, 2))) {
                try (IntentRouter router = new IntentRouter((query, current) -> java.util.List.copyOf(candidates),
                        query -> cardinality,
                        pack, Duration.ofSeconds(1))) {
                    assertThat(router.route("业务请求", "unknown", session).fast())
                            .isEqualTo(cardinality == TaskCardinality.SINGLE && candidates.size() == 1);
                }
            }
        }
    }

    @Test
    void timeoutCancelsServiceAndCannotAuthorizeExecution() throws Exception {
        CountDownLatch interrupted = new CountDownLatch(1);
        IntentRecognition recall = (query, current) -> {
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException exception) {
                    interrupted.countDown();
                }
                return java.util.List.copyOf(pack.cards().subList(0, 1));
        };
        try (IntentRouter router = new IntentRouter(recall, query -> TaskCardinality.SINGLE, pack, Duration
                .ofMillis(100))) {
            var decision = router.route("查容量", "", session);
            assertThat(decision.fast()).isFalse();
            assertThat(decision.reason()).isEqualTo("analysis_unavailable");
            assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static IntentRecognition recall(AtomicInteger calls, List<CandidateCard> candidates) {
        return (query, session) -> {
            calls.incrementAndGet();
            return java.util.List.copyOf(candidates);
        };
    }

    private static TaskCardinalityAnalysis cardinality(AtomicInteger calls, TaskCardinality cardinality) {
        return query -> {
            calls.incrementAndGet();
            return cardinality;
        };
    }

    @Test
    void singleTaskRanksOnceAndKeepsChosenCard() {
        AtomicInteger analysisCalls = new AtomicInteger();
        AtomicInteger arbitrationCalls = new AtomicInteger();
        List<CandidateCard> candidates = pack.cards().subList(0, 2);
        IntentArbitration arbitration = (query, recalled) -> {
            assertThat(analysisCalls).hasValue(2);
            assertThat(query.query()).isEqualTo("我要调整线上会议时间");
            assertThat(recalled).containsExactlyElementsOf(candidates);
            arbitrationCalls.incrementAndGet();
            return List.of(2);
        };
        try (IntentRouter router = new IntentRouter(recall(analysisCalls, candidates), cardinality(analysisCalls,
                TaskCardinality.SINGLE),
                pack, Duration.ofSeconds(1), arbitration, Duration.ofSeconds(1))) {
            var decision = router.route("我要调整线上会议时间", "", session);
            assertThat(decision.fast()).isTrue();
            assertThat(decision.reason()).isEqualTo("arbitrated_single");
            assertThat(decision.candidates()).containsExactly(candidates.get(1));
            assertThat(decision.candidates().get(0)).isSameAs(candidates.get(1));
            assertThat(arbitrationCalls).hasValue(1);
        }
    }

    @Test
    void explicitSingleEmptyMultipleOrUnknownNeverInvokeArbitration() {
        AtomicInteger calls = new AtomicInteger();
        IntentArbitration arbitration = (query, candidates) -> {
            calls.incrementAndGet();
            return List.of(1);
        };
        for (TaskCardinality cardinality : TaskCardinality.values()) {
            for (List<CandidateCard> candidates : List.of(List.<CandidateCard>of(), pack.cards().subList(0, 1),
                    pack.cards().subList(0, 2))) {
                if (cardinality == TaskCardinality.SINGLE && candidates.size() == 2) {
                    continue;
                }
                try (IntentRouter router = new IntentRouter((query, current) -> java.util.List.copyOf(candidates),
                        query -> cardinality, pack,
                        Duration.ofSeconds(1), arbitration, Duration.ofSeconds(1))) {
                    router.route("业务请求", "", session);
                    assertThat(router.route("明确请求", "cap.workspace.capacity.query", session).fast()).isTrue();
                }
            }
        }
        assertThat(calls).hasValue(0);
    }

    @Test
    void unknownInvalidFailedRankingKeepChoicesNeverAllowFastPath() {
        List<IntentArbitration> arbitrations = List.of((query, candidates) -> List.of(), (query, candidates) ->
                List.of(0),
                (query, candidates) -> List.of(3), (query, candidates) -> {
                    throw new IllegalStateException("model failed");
                });
        List<CandidateCard> candidates = pack.cards().subList(0, 2);
        for (IntentArbitration arbitration : arbitrations) {
            try (IntentRouter router = new IntentRouter((query, current) -> java.util.List.copyOf(candidates),
                    query -> TaskCardinality.SINGLE,
                    pack, Duration.ofSeconds(1), arbitration, Duration.ofSeconds(1))) {
                var decision = router.route("办理业务", "", session);
                assertThat(decision.fast()).isFalse();
                assertThat(decision.candidates()).containsExactlyElementsOf(candidates);
                assertThat(decision.reason()).startsWith("arbitration_");
            }
        }
    }

    @Test
    void twoOrThreeChosenCandidatesRemainOrderedAndRequireClarification() {
        List<CandidateCard> candidates = pack.cards();
        for (List<Integer> indices : List.of(List.of(3, 1), List.of(3, 1, 2))) {
            try (IntentRouter router = new IntentRouter((query, current) -> java.util.List.copyOf(candidates),
                    query -> TaskCardinality.SINGLE,
                    pack, Duration.ofSeconds(1), (query, recalled) -> indices, Duration.ofSeconds(1))) {
                var decision = router.route("业务请求", "", session);
                assertThat(decision.fast()).isFalse();
                assertThat(decision.reason()).isEqualTo("arbitrated_multiple");
                assertThat(decision.candidates()).containsExactlyElementsOf(indices.stream().map(index ->
                        candidates.get(index - 1)).toList());
                assertThat(decision.candidates().get(0)).isSameAs(candidates.get(2));
            }
        }
    }

    @Test
    void customArbitrationCanRetainAllCandidatesWithoutBeingUnavailable() {
        try (IntentRouter router = new IntentRouter((query, current) -> java.util.List.copyOf(pack.cards()),
                query -> TaskCardinality.SINGLE,
                pack, Duration.ofSeconds(1), (query, candidates) -> java.util.stream.IntStream
                        .rangeClosed(1, candidates.size()).boxed().toList(), Duration.ofSeconds(1))) {
            assertThat(pack.cards().size()).isGreaterThan(3);
            var decision = router.route("业务请求", "", session);
            assertThat(decision.fast()).isFalse();
            assertThat(decision.reason()).isEqualTo("arbitrated_multiple");
            assertThat(decision.candidates()).containsExactlyElementsOf(pack.cards());
        }
    }

    @Test
    void rejectsBadCustomArbitrationListsRatherThanSilentlyTruncating() {
        List<IntentArbitration> invalid = List.of((query, candidates) -> null,
                (query, candidates) -> java.util.Arrays.asList(1, null), (query, candidates) -> List.of(1, 1),
                (query, candidates) -> List.of(-1), (query, candidates) -> List.of(candidates.size() + 1));
        for (IntentArbitration arbitration : invalid) {
            try (IntentRouter router = new IntentRouter((query, current) -> java.util.List.copyOf(pack.cards()),
                    query -> TaskCardinality
                    .SINGLE,
                    pack, Duration.ofSeconds(1), arbitration, Duration.ofSeconds(1))) {
                var decision = router.route("业务请求", "", session);
                assertThat(decision.fast()).isFalse();
                assertThat(decision.reason()).isEqualTo("arbitration_unavailable");
                assertThat(decision.candidates()).containsExactlyElementsOf(pack.cards());
            }
        }
    }

    @Test
    void rankingHasIndependentTimeoutAndCancelsWithoutDiscardingRecall() throws Exception {
        CountDownLatch interrupted = new CountDownLatch(1);
        IntentArbitration arbitration = (query, candidates) -> {
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException exception) {
                interrupted.countDown();
                throw exception;
            }
            return List.of(1);
        };
        List<CandidateCard> candidates = pack.cards().subList(0, 2);
        try (IntentRouter router = new IntentRouter((query, current) -> java.util.List.copyOf(candidates),
                query -> TaskCardinality.SINGLE,
                pack, Duration.ofSeconds(2), arbitration, Duration.ofMillis(100))) {
            var decision = router.route("业务", "", session);
            assertThat(decision.fast()).isFalse();
            assertThat(decision.reason()).isEqualTo("arbitration_unavailable");
            assertThat(decision.candidates()).containsExactlyElementsOf(candidates);
            assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void explicitUserChoiceReferenceCannotBeOverriddenByModelRanking() {
        CandidateCard online = pack.cards().stream()
                .filter(card -> "cap.meeting.online.reschedule".equals(card.id())).findFirst().orElseThrow();
        CandidateCard onsite = pack.cards().stream().filter(card -> "cap.meeting.onsite.reschedule".equals(card.id()))
                .findFirst().orElseThrow();
        CandidateChoices.remember(session, "我要改期", online);
        AtomicInteger calls = new AtomicInteger();
        try (IntentRouter router = new IntentRouter((query, current) -> java.util.List.copyOf(List.of(online, onsite)),
                query ->
                TaskCardinality.SINGLE,
                pack, Duration.ofSeconds(1), (query, candidates) -> {
                    calls.incrementAndGet();
                    return List.of(2);
                }, Duration.ofSeconds(1))) {
            var decision = router.route("继续改期", "", session);
            assertThat(decision.fast()).isFalse();
            assertThat(decision.reason()).isEqualTo("SINGLE");
            assertThat(calls).hasValue(0);
            var unknownExplicit = router.route("继续改期", "unknown-intent", session);
            assertThat(unknownExplicit.reason()).isEqualTo("arbitrated_single");
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void callerPausePropagatesCancellationInsteadOfStartingSlowPlanning() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        var propagated = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        IntentArbitration arbitration = (query, candidates) -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException exception) {
                cancelled.countDown();
                throw exception;
            }
            return List.of(1);
        };
        try (IntentRouter router = new IntentRouter((query, current) -> java.util.List.copyOf(pack.cards().subList(0,
                2)), query ->
                TaskCardinality.SINGLE,
                pack, Duration.ofSeconds(1), arbitration, Duration.ofSeconds(5))) {
            Runnable action = () -> {
                try {
                    router.route("业务", "", session);
                } catch (CancellationException exception) {
                    propagated.set(exception);
                } finally {
                    completed.countDown();
                }
            };
            var pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
            try {
                var caller = pool.submit(action);
                assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(caller.cancel(true)).isTrue();
                assertThat(completed.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(propagated.get()).isInstanceOf(CancellationException.class);
                assertThat(cancelled.await(1, TimeUnit.SECONDS)).isTrue();
            } finally {
                pool.shutdownNow();
                assertThat(pool.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
            }
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.interaction.narration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.moaagent.support.RailTestSupport;
import com.moaagent.support.RailTestSupport.RecordingSession;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 验证阶段时延画像与完整句子播放生命周期。
 *
 * @since 0.1.0
 */
class StageLatencyNarrationTest {
    private static ProgressNarrationCoordinator coordinator(NarrationPlan plan, StageLatencyProfileProvider profiles) {
        return new ProgressNarrationCoordinator(context -> Optional.of(plan),
                new NarrationSettings(true, 8, Duration.ofSeconds(8)), profiles);
    }

    private static String text(RecordingSession session) {
        return session.streams.stream().map(event -> RailTestSupport.mapValue(event.getPayload()))
                .map(payload -> String.valueOf(payload.get("content"))).collect(java.util.stream.Collectors.joining());
    }

    @Test
    void modelProfileDescribesEntireHiddenCallNotNarrationDelay() {
        var profile = StageLatencyProfile.model(Duration.ofMillis(500), Duration.ofMillis(80), 26,
                Duration.ofSeconds(4));
        assertThat(profile.expectedDuration()).isEqualTo(Duration.ofMillis(2500));
        assertThatThrownBy(() -> new StageLatencyProfile(Duration.ofSeconds(2), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        var plan = NarrationPlan.sentences(List.of("正在处理您的请求。", "请继续等待。"), Duration.ofSeconds(5), 1);
        var session = new RecordingSession();
        try (var progress = coordinator(plan, context -> Optional.of(profile))) {
            var scope = progress.start(session, NarrationStage.MODEL_MAIN, Map.of());
            await().pollInterval(Duration.ofMillis(5)).atMost(Duration.ofMillis(450))
                    .until(() -> !session.streams.isEmpty());
            scope.close();
            assertThat(text(session)).isEqualTo("正在处理您的请求。");
            assertThat(RailTestSupport.eventNames(session)).endsWith("think_end");
        }
    }

    @Test
    void failuresCancellationAndPreemptionCompleteOnlyStartedSentence() {
        var plan = NarrationPlan.sentences(List.of("正在核对本次请求，请稍候。", "尚未开始的续接。"), Duration.ofSeconds(5), 1);
        for (String reason : List.of("completed", "failed", "cancelled", "superseded", "interrupted_or_failed",
                "unavailable", "replaced")) {
            var session = new RecordingSession();
            try (var progress = coordinator(plan, context -> Optional.of(
                    new StageLatencyProfile(Duration.ofSeconds(2), Duration.ofSeconds(3))))) {
                var scope = progress.start(session, NarrationStage.MODEL_MAIN, Map.of());
                await().pollInterval(Duration.ofMillis(5)).atMost(Duration.ofSeconds(1))
                        .until(() -> !session.streams.isEmpty());
                scope.finish(reason);
                scope.close();
                assertThat(text(session)).isEqualTo("正在核对本次请求，请稍候。");
                assertThat(RailTestSupport.eventNames(session)).endsWith("think_end");
                int count = session.streams.size();
                await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(1))
                        .untilAsserted(() -> assertThat(session.streams).hasSize(count));
            }
        }
    }

    @Test
    void noUnstartedContinuationIsFlushedWhenBetweenSentences() {
        var plan = NarrationPlan.sentences(List.of("等待。", "不要提前输出。"), Duration.ofSeconds(5), 1);
        var session = new RecordingSession();
        try (var progress = coordinator(plan, context -> Optional.of(
                new StageLatencyProfile(Duration.ofMillis(100), Duration.ofSeconds(3))))) {
            var scope = progress.start(session, NarrationStage.MODEL_MAIN, Map.of());
            await().atMost(Duration.ofSeconds(1)).until(() -> "等待。".equals(text(session)));
            scope.close();
            assertThat(text(session)).isEqualTo("等待。");
        }
    }

    @Test
    void longTailStartsContinuationOnlyAfterThresholdAndDoesNotRepeat() {
        var plan = NarrationPlan.sentences(List.of("等待。", "仍在处理中。"), Duration.ofSeconds(4), 1);
        var session = new RecordingSession();
        AtomicInteger resolved = new AtomicInteger();
        try (var progress = coordinator(plan, context -> {
            resolved.incrementAndGet();
            return Optional.of(new StageLatencyProfile(Duration.ofMillis(100), Duration.ofMillis(700)));
        })) {
            long started = System.nanoTime();
            var scope = progress.start(session, NarrationStage.MODEL_MAIN, Map.of());
            await().atMost(Duration.ofSeconds(1)).until(() -> "等待。".equals(text(session)));
            await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(1))
                    .untilAsserted(() -> assertThat(text(session)).isEqualTo("等待。"));
            await().atMost(Duration.ofSeconds(2)).until(() -> "等待。仍在处理中。".equals(text(session)));
            assertThat(Duration.ofNanos(System.nanoTime() - started).toMillis()).isGreaterThanOrEqualTo(690);
            assertThat(resolved).hasValue(1);
            scope.close();
            assertThat(text(session)).isEqualTo("等待。仍在处理中。");
        }
    }

    @Test
    void sentenceFactoryKeepsUnicodeAndWhitespaceAndValidatesBoundaries() {
        var plan = NarrationPlan.sentences(List.of("  正在😀处理中。  ", " Please wait. "), Duration.ofSeconds(2), 1);
        assertThat(String.join("", plan.segments())).isEqualTo("  正在😀处理中。   Please wait. ");
        assertThat(plan.sentenceEnds()).hasSize(2);
        assertThat(plan.sentences()).containsExactly("  正在😀处理中。  ", " Please wait. ");
        assertThatThrownBy(() -> NarrationPlan.sentences(List.of(" "), Duration.ofSeconds(1), 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NarrationPlan.sentences(List.of("等待。"), Duration.ZERO, 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void brokenProfileFallsBackAndEarlyCompletionShowsFirstSentence() {
        var plan = NarrationPlan.sentences(List.of("等待。", "不要输出。"), Duration.ofSeconds(3), 1);
        var session = new RecordingSession();
        try (var progress = coordinator(plan, context -> {
            throw new IllegalStateException("profile failure");
        })) {
            synchronized (session) {
                assertThat(progress.call(session, NarrationStage.MODEL_MAIN, Map.of(), () -> "result"))
                        .isEqualTo("result");
                assertThat(text(session)).isEqualTo("等待。");
            }
        }
    }
}

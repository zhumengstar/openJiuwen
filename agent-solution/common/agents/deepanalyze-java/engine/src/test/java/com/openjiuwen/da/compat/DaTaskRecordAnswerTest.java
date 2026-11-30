/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static com.openjiuwen.da.compat.DaChunkFixtures.ALLOW;
import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.compat.DaTaskRecord.AnswerAdmission;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 权限确认回答簿：同一轮并行的几条确认，后面几条在前一条续跑期间作答时先存下，
 * 运行停到这条确认时取出续跑；不属于本任务、重复、任务已结束的回答一律拒绝。
 *
 * @since 0.1.3
 */
class DaTaskRecordAnswerTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaTaskRecordAnswerTest.class);

    @Test
    void awaiting_targetedAnswerClaimsThatAskNotTheLatest() {
        DaTaskRecord record = awaitingWith("call_a", "call_b");

        AnswerAdmission admission = record.admitAnswer("call_a", ALLOW);

        assertThat(admission.kind()).isEqualTo(AnswerAdmission.Kind.CLAIMED);
        assertThat(admission.permissionToolCallId()).isEqualTo("call_a");
        assertThat(record.isAwaitingQuestion()).isFalse();
        assertThat(record.getPendingPermissionToolCallId()).isEqualTo("call_b");
    }

    @Test
    void awaiting_untargetedAnswerDefaultsToLatestAsk() {
        DaTaskRecord record = awaitingWith("call_a", "call_b");

        AnswerAdmission admission = record.admitAnswer(null, ALLOW);

        assertThat(admission.permissionToolCallId()).isEqualTo("call_b");
    }

    @Test
    void awaitingPlainQuestion_untargetedAnswerIsPlainText() {
        DaTaskRecord record = new DaTaskRecord("t1", "s1", "general", "问题");
        record.settleAwaiting(true);

        AnswerAdmission admission = record.admitAnswer(null, ALLOW);

        assertThat(admission.kind()).isEqualTo(AnswerAdmission.Kind.CLAIMED);
        assertThat(admission.permissionToolCallId()).as("没有权限确认，按普通文本续跑").isNull();
    }

    @Test
    void running_answerForIssuedAskIsQueuedThenTakenWhenRunStopsThere() {
        DaTaskRecord record = runningAfterAnsweringA("call_a", "call_b");

        AnswerAdmission early = record.admitAnswer("call_b", ALLOW);
        boolean isSuppressed = record.notePermissionAsk("call_b");
        Map<String, Object> taken = record.settleAwaiting(true);

        assertThat(early.kind()).isEqualTo(AnswerAdmission.Kind.QUEUED);
        assertThat(isSuppressed).as("重发的提问已有回答，不再推给前端").isTrue();
        assertThat(taken).containsExactly(Map.entry("call_b", ALLOW));
        assertThat(record.isAwaitingQuestion()).as("带着回答续跑，不进入待答").isFalse();
        assertThat(record.getPendingPermissionToolCallId()).isNull();
    }

    @Test
    void running_duplicateUnknownOrUntargetedAnswersRejected() {
        DaTaskRecord record = runningAfterAnsweringA("call_a", "call_b");

        assertThat(record.admitAnswer("call_b", ALLOW).kind()).isEqualTo(AnswerAdmission.Kind.QUEUED);
        assertThat(record.admitAnswer("call_b", ALLOW).kind()).as("同一条只收一次")
                .isEqualTo(AnswerAdmission.Kind.REJECTED);
        assertThat(record.admitAnswer("call_a", ALLOW).kind()).as("已答过").isEqualTo(AnswerAdmission.Kind.REJECTED);
        assertThat(record.admitAnswer("call_other", ALLOW).kind()).as("不属于本任务")
                .isEqualTo(AnswerAdmission.Kind.REJECTED);
        assertThat(record.admitAnswer(null, ALLOW).kind()).as("不带 toolCallId 维持现状")
                .isEqualTo(AnswerAdmission.Kind.REJECTED);
    }

    @Test
    void awaiting_answerForAnotherTaskAskRejectedWithoutClaiming() {
        DaTaskRecord record = awaitingWith("call_a");

        AnswerAdmission admission = record.admitAnswer("call_elsewhere", ALLOW);

        assertThat(admission.kind()).isEqualTo(AnswerAdmission.Kind.REJECTED);
        assertThat(record.isAwaitingQuestion()).as("没被错误的回答认领").isTrue();
    }

    @Test
    void settle_staleEarlyAnswerDroppedAndTaskAwaits() {
        DaTaskRecord record = runningAfterAnsweringA("call_a", "call_b");
        record.admitAnswer("call_b", ALLOW);

        // 续跑停在另一条新的确认上，call_b 没有再被问到
        record.notePermissionAsk("call_c");

        Map<String, Object> taken = record.settleAwaiting(true);

        assertThat(taken).isEmpty();
        assertThat(record.isAwaitingQuestion()).isTrue();
        assertThat(record.getPendingPermissionToolCallId()).isEqualTo("call_c");
        assertThat(record.admitAnswer("call_b", ALLOW).kind()).isEqualTo(AnswerAdmission.Kind.REJECTED);
    }

    @Test
    void settleWithoutResumeAbility_alwaysAwaits() {
        DaTaskRecord record = runningAfterAnsweringA("call_a", "call_b");
        record.admitAnswer("call_b", ALLOW);
        record.notePermissionAsk("call_b");

        assertThat(record.settleAwaiting(false)).isEmpty();
        assertThat(record.isAwaitingQuestion()).isTrue();
    }

    @Test
    void finishedTask_clearsQueuedAnswersAndRejectsNewOnes() {
        DaTaskRecord record = runningAfterAnsweringA("call_a", "call_b");
        record.admitAnswer("call_b", ALLOW);

        record.markFinished("cancelled", null, null);

        assertThat(record.admitAnswer("call_b", ALLOW).kind()).isEqualTo(AnswerAdmission.Kind.REJECTED);
        assertThat(record.settleAwaiting(true)).isEmpty();
    }

    @Test
    void reAskOfStillOpenQuestion_suppressedNewOneShown() {
        // 每答一条续跑停下时，core 把剩下仍待确认的提问全部重发一遍
        DaTaskRecord record = runningAfterAnsweringA("call_a", "call_b", "call_c");

        assertThat(record.notePermissionAsk("call_b")).as("已下发、还没答：不再推").isTrue();
        assertThat(record.notePermissionAsk("call_c")).isTrue();
        assertThat(record.notePermissionAsk("call_d")).as("新的确认照常推").isFalse();
        assertThat(record.settleAwaiting(true)).isEmpty();
        assertThat(record.getPendingPermissionToolCallId()).isEqualTo("call_d");
        assertThat(record.admitAnswer("call_b", ALLOW).kind()).as("重发被压下的仍可作答")
                .isEqualTo(AnswerAdmission.Kind.CLAIMED);
    }

    @Test
    void racingAnswerAndSettle_answerNeverLost() throws Exception {
        ExecutorService pool = racePool();
        try {
            for (int round = 0; round < 500; round++) {
                DaTaskRecord record = runningAfterAnsweringA("call_a", "call_b");
                record.notePermissionAsk("call_b");
                CountDownLatch go = new CountDownLatch(1);
                Future<AnswerAdmission> answer = pool.submit(() -> {
                    go.await();
                    return record.admitAnswer("call_b", ALLOW);
                });
                Future<Map<String, Object>> settle = pool.submit(() -> {
                    go.await();
                    return record.settleAwaiting(true);
                });
                go.countDown();
                AnswerAdmission admission = answer.get(5, TimeUnit.SECONDS);
                Map<String, Object> taken = settle.get(5, TimeUnit.SECONDS);

                // 要么回答认领了待答，要么先存下并被收尾取走：两者必居其一，不会两头落空
                boolean isClaimed = admission.kind() == AnswerAdmission.Kind.CLAIMED;
                boolean isTaken = admission.kind() == AnswerAdmission.Kind.QUEUED && taken.containsKey("call_b");
                assertThat(isClaimed ^ isTaken).as("round %d: %s / %s", round, admission, taken).isTrue();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // 两个线程并发作答与收尾（与原先的固定两线程池同配置）；任务异常经 Future 取回，线程上的意外异常记日志
    private static ExecutorService racePool() {
        ThreadFactory base = Executors.defaultThreadFactory();
        return new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), runnable -> {
            Thread thread = base.newThread(runnable);
            thread.setUncaughtExceptionHandler((failed, error) ->
                    LOGGER.error("answer thread {} stopped on an uncaught error", failed.getName(), error));
            return thread;
        });
    }

    private static DaTaskRecord awaitingWith(String... toolCallIds) {
        DaTaskRecord record = new DaTaskRecord("t1", "s1", "general", "并行两个需确认的工具");
        record.beginRun();
        for (String id : toolCallIds) {
            record.notePermissionAsk(id);
        }
        assertThat(record.settleAwaiting(true)).isEmpty();
        return record;
    }

    // 答了 call_a、带着回答续跑中
    private static DaTaskRecord runningAfterAnsweringA(String... toolCallIds) {
        DaTaskRecord record = awaitingWith(toolCallIds);
        record.admitAnswer("call_a", ALLOW);
        record.beginRun();
        return record;
    }
}

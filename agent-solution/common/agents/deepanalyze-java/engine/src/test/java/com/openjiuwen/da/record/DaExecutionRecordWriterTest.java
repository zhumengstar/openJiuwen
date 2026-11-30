/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.ownstore.DaWorkflowLogRepo;
import com.openjiuwen.da.ownstore.DaWorkflowLogRow;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DaExecutionRecordWriter 单测（L2 §7.4 覆盖重点：分级丢弃与 drop_marker、
 * 毒行隔离不卡批、原位重试、类内限量拒绝、优雅排空、writer 存活监视）。
 * 仓储经桩承载——批次失败/成功脚本化，不依赖真实 DB；丢失断言以落库的
 * drop_marker 行为准（自记账端到端——marker 即销账后的唯一持久证据）。
 *
 * @since 0.1.4
 */
public class DaExecutionRecordWriterTest {
    private static final long AWAIT_MS = 10_000L;

    /**
     * 溢出淘汰三级偏好：delta 先逐、受护五类最后逐；恢复后按 workflow 补
     * drop_marker（turn＝既有最大 turn+1）并销账。
     *
     * @throws Exception 等待中断
     */
    @Test
    void overflowEvictsDeltaFirst_andMarkerEmittedOnRecovery() throws Exception {
        ScriptedLogRepo repo = new ScriptedLogRepo();
        repo.blockFirstBatch = new CountDownLatch(1);
        DaRecordCounters counters = new DaRecordCounters();
        DaExecutionRecordWriter writer = new DaExecutionRecordWriter(repo, counters,
                new DaExecutionRecordWriter.Limits(4, 2, 10, 50));
        try {
            // 先钉住 writer（首批单行阻塞），再回填队列至容量制造确定性溢出
            writer.enqueueLog(row("wf-main", "answer"), "tenant-a");
            assertThat(repo.awaitBlocked()).isTrue();
            writer.enqueueLog(row("wf-f", "answer"), "tenant-a");
            writer.enqueueLog(row("wf-e", "llm_output"), "tenant-a");
            writer.enqueueLog(row("wf-g", "answer"), "tenant-a");
            writer.enqueueLog(row("wf-h", "llm_reasoning"), "tenant-a");
            // 容量 4 已满：本笔触发三级偏好淘汰——最旧 delta（wf-e）被逐
            writer.enqueueLog(row("wf-i", "answer"), "tenant-a");
            repo.blockFirstBatch.countDown();
            await(() -> repo.markerFor("wf-e") != null);
            // 淘汰面：偏好淘汰首逐 wf-e（最旧 delta）；触发后队列仍满，marker
            // 自身入队会再逐下一最旧 delta（wf-h）并自我记账补 marker——梯子
            // 的诚实级联（排空后自限），wf-h 存活与否不作断言
            assertThat(repo.inserted.stream()
                    .filter(r -> !"drop_marker".equals(r.eventType()))
                    .map(DaWorkflowLogRow::workflowId))
                    .doesNotContain("wf-e")
                    .contains("wf-main", "wf-f", "wf-g", "wf-i");
            DaWorkflowLogRow marker = repo.markerFor("wf-e");
            assertThat(marker.turn()).isEqualTo(5);
            assertThat(marker.contentJson()).contains("droppedCount", "droppable.enqueue_drop");
            // 销账：marker 落库后无未销账窗口（级联窗口销账有竞态窗——await）
            await(() -> counters.totalDropped() == 0L);
        } finally {
            writer.shutdown(2_000L);
        }
    }

    /**
     * 瞬态失败原位重试：不回队尾、重试同一批次直至成功，零丢失。
     *
     * @throws Exception 等待中断
     */
    @Test
    void transientFailure_retriesInPlaceUntilSuccess() throws Exception {
        ScriptedLogRepo repo = new ScriptedLogRepo();
        repo.failNextBatches.set(2);
        repo.failState = "08001";
        DaRecordCounters counters = new DaRecordCounters();
        DaExecutionRecordWriter writer = new DaExecutionRecordWriter(repo, counters,
                new DaExecutionRecordWriter.Limits(100, 10, 10, 50));
        try {
            writer.enqueueLog(row("wf-1", "answer"), "tenant-a");
            writer.enqueueLog(row("wf-1", "tool_result"), "tenant-a");
            await(() -> repo.inserted.size() == 2);
            assertThat(counters.totalDropped()).isZero();
            assertThat(repo.inserted.stream().map(DaWorkflowLogRow::workflowId))
                    .containsExactly("wf-1", "wf-1");
        } finally {
            writer.shutdown(2_000L);
        }
    }

    /**
     * 永久类毒行隔离：整批 22xxx 失败→逐行定位，毒行计丢失（marker 持证）、
     * 好行保留、writer 不卡死继续排空。
     *
     * @throws Exception 等待中断
     */
    @Test
    void permanentPoisonRow_quarantinedOthersSurvive() throws Exception {
        ScriptedLogRepo repo = new ScriptedLogRepo();
        repo.failMultiRowBatch = "22P02";
        repo.poisonEventType = "tool_result";
        DaRecordCounters counters = new DaRecordCounters();
        DaExecutionRecordWriter writer = new DaExecutionRecordWriter(repo, counters,
                new DaExecutionRecordWriter.Limits(100, 10, 10, 50));
        try {
            writer.enqueueLog(row("wf-1", "answer"), "tenant-a");
            writer.enqueueLog(row("wf-1", "tool_result"), "tenant-a");
            await(() -> repo.markerFor("wf-1") != null);
            assertThat(repo.inserted.stream().map(DaWorkflowLogRow::eventType))
                    .contains("answer")
                    .doesNotContain("tool_result");
            assertThat(repo.markerFor("wf-1").contentJson())
                    .contains("droppable.write_loss");
            await(() -> counters.totalDropped() == 0L);
        } finally {
            writer.shutdown(2_000L);
        }
    }

    /**
     * 免丢弃类内限量：上界击穿记 ERROR＋放弃＋计数（REJECTED）——断言在
     * writer 被钉住期间进行（无 noteSuccess、无销账竞争），先到的操作
     * 照常执行。
     *
     * @throws Exception 等待中断
     */
    @Test
    void protectedCapExceeded_rejectedAndCounted() throws Exception {
        ScriptedLogRepo repo = new ScriptedLogRepo();
        DaRecordCounters counters = new DaRecordCounters();
        repo.blockFirstBatch = new CountDownLatch(1);
        DaExecutionRecordWriter writer = new DaExecutionRecordWriter(repo, counters,
                new DaExecutionRecordWriter.Limits(100, 2, 1, 50));
        try {
            writer.enqueueLog(row("wf-1", "answer"), "tenant-a");
            assertThat(repo.awaitBlocked()).isTrue();
            AtomicBoolean ran1 = new AtomicBoolean(false);
            AtomicBoolean rejectedRan = new AtomicBoolean(false);
            writer.enqueueNonDroppable(() -> ran1.set(true), "tenant-a", "wf-1");
            writer.enqueueNonDroppable(() -> {
            }, "tenant-a", "wf-1");
            // 第三个免丢弃操作：类内上界 2 已满 → 拒绝＋计数（不回压、不执行）
            writer.enqueueNonDroppable(() -> rejectedRan.set(true), "tenant-a", "wf-1");
            List<DaRecordCounters.DropWindow> windows = counters.drainPending();
            assertThat(windows).hasSize(1);
            assertThat(windows.get(0).workflowId()).isEqualTo("wf-1");
            assertThat(windows.get(0).countsSnapshot())
                    .containsEntry("non_droppable.rejected", 1L);
            repo.blockFirstBatch.countDown();
            await(() -> ran1.get());
            assertThat(rejectedRan.get()).isFalse();
        } finally {
            writer.shutdown(2_000L);
        }
    }

    /**
     * 未分类失败（SQLState null）有界重试后成功——三分类第三类的重试面。
     *
     * @throws Exception 等待中断
     */
    @Test
    void unclassifiedFailure_retriesThenSucceeds() throws Exception {
        ScriptedLogRepo repo = new ScriptedLogRepo();
        repo.failNextBatches.set(2);
        repo.failState = null;
        DaRecordCounters counters = new DaRecordCounters();
        DaExecutionRecordWriter writer = new DaExecutionRecordWriter(repo, counters,
                new DaExecutionRecordWriter.Limits(100, 10, 10, 50));
        try {
            writer.enqueueLog(row("wf-1", "answer"), "tenant-a");
            await(() -> repo.inserted.size() == 1);
            assertThat(counters.totalDropped()).isZero();
        } finally {
            writer.shutdown(2_000L);
        }
    }

    /**
     * 优雅排空：关停 deadline 内队列清空、全部落库。
     *
     * @throws Exception 等待中断
     */
    @Test
    void shutdownDrainsQueue() throws Exception {
        ScriptedLogRepo repo = new ScriptedLogRepo();
        DaRecordCounters counters = new DaRecordCounters();
        repo.blockFirstBatch = new CountDownLatch(1);
        DaExecutionRecordWriter writer = new DaExecutionRecordWriter(repo, counters,
                new DaExecutionRecordWriter.Limits(100, 10, 10, 50));
        for (int i = 0; i < 6; i++) {
            writer.enqueueLog(row("wf-1", "answer"), "tenant-a");
        }
        assertThat(repo.awaitBlocked()).isTrue();
        repo.blockFirstBatch.countDown();
        writer.shutdown(5_000L);
        assertThat(repo.inserted).hasSize(6);
        assertThat(counters.totalDropped()).isZero();
    }

    /**
     * writer 存活监视：意外 Throwable（Error）计崩溃丢失（marker 持证）并
     * 自动重建，后续写入恢复服务。
     *
     * @throws Exception 等待中断
     */
    @Test
    void writerCrash_restartsAndServesAgain() throws Exception {
        ScriptedLogRepo repo = new ScriptedLogRepo();
        repo.blockFirstBatch = new CountDownLatch(1);
        repo.crashOnce.set(true);
        DaRecordCounters counters = new DaRecordCounters();
        DaExecutionRecordWriter writer = new DaExecutionRecordWriter(repo, counters,
                new DaExecutionRecordWriter.Limits(100, 10, 10, 50));
        try {
            // 钉住首批（wf-1），再入队 wf-2——释放后首批抛 Error：在途切片
            // 计崩溃丢失，重建循环续写 wf-2
            writer.enqueueLog(row("wf-1", "answer"), "tenant-a");
            assertThat(repo.awaitBlocked()).isTrue();
            writer.enqueueLog(row("wf-2", "answer"), "tenant-b");
            repo.blockFirstBatch.countDown();
            await(() -> repo.inserted.stream()
                    .anyMatch(r -> "wf-2".equals(r.workflowId())));
            await(() -> repo.markerFor("wf-1") != null);
            assertThat(repo.markerFor("wf-1").contentJson())
                    .contains("droppable.write_loss");
            await(() -> counters.totalDropped() == 0L);
        } finally {
            writer.shutdown(5_000L);
        }
    }

    /**
     * 记账自引用断路（B1 回归）：marker 自身被 FK 隔离只记 ERROR 不开新
     * 窗——不触发「隔离损失再生 marker」的热循环。
     *
     * @throws Exception 等待中断
     */
    @Test
    void quarantinedMarker_doesNotRegenerate() throws Exception {
        ScriptedLogRepo repo = new ScriptedLogRepo();
        repo.failMultiRowBatch = "23P01";
        repo.poisonEventType = "drop_marker";
        DaRecordCounters counters = new DaRecordCounters();
        DaExecutionRecordWriter writer = new DaExecutionRecordWriter(repo, counters,
                new DaExecutionRecordWriter.Limits(100, 10, 10, 50));
        try {
            writer.enqueueLog(row("wf-ghost", "answer"), "tenant-a");
            writer.enqueueLog(row("wf-ghost", "drop_marker"), "tenant-a");
            await(() -> repo.inserted.size() == 1);
            // answer 落库、marker 被隔离——断路后无新窗口（totalDropped 恒 0）。
            // 确定性断言＝marker 行的单行插入尝试次数恰为 1（断路器失效时
            // 每个再生周期 +1，实测热循环节拍 ≈50ms/次）
            Thread.sleep(500L);
            assertThat(counters.totalDropped()).isZero();
            assertThat(repo.markerInsertAttempts.get()).isEqualTo(1);
            assertThat(repo.inserted.stream()
                    .filter(r -> "drop_marker".equals(r.eventType())).count()).isZero();
        } finally {
            writer.shutdown(2_000L);
        }
    }

    /**
     * 三级淘汰第一级回归：溢出时 delta（llm_usage）先逐——队头更旧的
     * 遥测 op 不被逐、受护 answer 全存活（第二/三级相对序与全受护场景
     * 登记为测试债务，本测试只锚定第一级方向）。
     *
     * @throws Exception 等待中断
     */
    @Test
    void evictionPreference_deltaEvictedBeforeOlderTelemetryOp() throws Exception {
        ScriptedLogRepo repo = new ScriptedLogRepo();
        repo.blockFirstBatch = new CountDownLatch(1);
        DaRecordCounters counters = new DaRecordCounters();
        DaExecutionRecordWriter writer = new DaExecutionRecordWriter(
                repo, counters, new DaExecutionRecordWriter.Limits(4, 2, 10, 50));
        try {
            writer.enqueueLog(row("wf-ev", "answer"), "tenant-a");
            assertThat(repo.awaitBlocked()).isTrue();
            // 队列回填至容量 4：op(第二级)/llm_usage(第一级)/answer×2(第三级)
            writer.enqueueDroppableOp(() -> {
            }, "tenant-a", "wf-ev");
            writer.enqueueLog(row("wf-ev", "llm_usage"), "tenant-a");
            writer.enqueueLog(row("wf-ev", "answer"), "tenant-a");
            writer.enqueueLog(row("wf-ev", "answer"), "tenant-a");
            // 第 5 项（满容后）触发溢出淘汰：第一级 delta（llm_usage）先逐
            writer.enqueueLog(row("wf-ev", "tool_call"), "tenant-a");
            List<DaRecordCounters.DropWindow> windows = counters.drainPending();
            assertThat(windows).hasSize(1);
            assertThat(windows.get(0).workflowId()).isEqualTo("wf-ev");
            assertThat(windows.get(0).countsSnapshot())
                    .containsEntry("droppable.enqueue_drop", 1L);
            repo.blockFirstBatch.countDown();
            await(() -> repo.inserted.stream()
                    .anyMatch(r -> "tool_call".equals(r.eventType())));
            // 存活断言：首钉 answer＋队列两 answer 全存活（受护第三级不在
            // 第一级淘汰面）；被逐的 llm_usage 不落库
            assertThat(repo.inserted.stream()
                    .filter(r -> "answer".equals(r.eventType())).count()).isEqualTo(3L);
            assertThat(repo.inserted.stream()
                    .filter(r -> "llm_usage".equals(r.eventType())).count()).isZero();
        } finally {
            writer.shutdown(2_000L);
        }
    }

    /**
     * writer 退出后的迟到入队只计数一次，不重复告警，也不再进入队列。
     */
    @Test
    void lateEnqueueAfterShutdown_countedOnceAndRejected() {
        ScriptedLogRepo repo = new ScriptedLogRepo();
        DaRecordCounters counters = new DaRecordCounters();
        DaExecutionRecordWriter writer = new DaExecutionRecordWriter(
                repo, counters, new DaExecutionRecordWriter.Limits(100, 10, 1, 50));
        writer.shutdown(500L);
        writer.enqueueLog(row("wf-late", "answer"), "tenant-late");
        writer.enqueueLog(row("wf-late2", "answer"), "tenant-late");
        writer.enqueueNonDroppable(() -> {
        }, "tenant-late", "wf-late");
        List<DaRecordCounters.DropWindow> windows = counters.drainPending();
        // 窗口按 workflow 分（wf-late 两笔＋wf-late2 一笔）——每笔恰计一次
        assertThat(windows).hasSize(2);
        assertThat(windows.stream().mapToLong(DaRecordCounters.DropWindow::totalCount).sum())
                .isEqualTo(3L);
        assertThat(windows).allSatisfy(w -> assertThat(w.tenantId()).isEqualTo("tenant-late"));
        assertThat(repo.inserted).isEmpty();
    }

    private static DaWorkflowLogRow row(final String workflowId, final String eventType) {
        return new DaWorkflowLogRow(UUID.randomUUID().toString(), workflowId,
                "agent", null, 1, eventType, null, "{\"k\":\"v\"}",
                null, null, null, null);
    }

    private static void await(final Condition condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + AWAIT_MS;
        while (!condition.reached() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }
        assertThat(condition.reached()).isTrue();
    }

    @FunctionalInterface
    private interface Condition {
        /**
         * 是否达到等待条件（轮询谓词——超时前的收口判定）。
         *
         * @return 条件达成（或超时前的末次判定）
         */
        boolean reached();
    }

    /**
     * 脚本化日志仓储：批次失败/成功按脚本推进，记录全部落库行。
     */
    private static final class ScriptedLogRepo extends DaWorkflowLogRepo {
        private final List<DaWorkflowLogRow> inserted = new CopyOnWriteArrayList<>();

        private final AtomicBoolean entered = new AtomicBoolean(false);

        private volatile CountDownLatch blockFirstBatch;

        private final AtomicInteger failNextBatches = new AtomicInteger(0);

        private volatile String failState;

        private volatile String failMultiRowBatch;

        private volatile String poisonEventType;

        private final AtomicBoolean crashOnce = new AtomicBoolean(false);

        private final AtomicInteger markerInsertAttempts = new AtomicInteger(0);

        private ScriptedLogRepo() {
            // 哑数据源：两方法全覆写，JdbcTemplate 构造需非 null（本版构造即校验）
            super(new org.springframework.jdbc.datasource.DriverManagerDataSource());
        }

        private boolean awaitBlocked() throws InterruptedException {
            long deadline = System.currentTimeMillis() + AWAIT_MS;
            while (!entered.get() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            return entered.get();
        }

        private DaWorkflowLogRow markerFor(final String workflowId) {
            return inserted.stream()
                    .filter(r -> "drop_marker".equals(r.eventType())
                            && workflowId.equals(r.workflowId()))
                    .findFirst().orElse(null);
        }

        @Override
        public void batchInsert(final List<DaWorkflowLogRow> rows) {
            entered.set(true);
            CountDownLatch latch = blockFirstBatch;
            if (latch != null) {
                try {
                    latch.await(AWAIT_MS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ex) {
                    // 关停/催排收口（不恢复中断标志）
                }
            }
            if (crashOnce.compareAndSet(true, false)) {
                throw new UnknownError("scripted writer crash");
            }
            int remaining = failNextBatches.get();
            if (remaining > 0 && failNextBatches.compareAndSet(remaining, remaining - 1)) {
                throw wrapped("scripted failure #" + remaining, failState);
            }
            if (rows.size() > 1 && failMultiRowBatch != null) {
                throw wrapped("scripted multi-row failure", failMultiRowBatch);
            }
            if (rows.size() == 1 && poisonEventType != null
                    && poisonEventType.equals(rows.get(0).eventType())) {
                if (DaExecutionRecordWriter.DROP_MARKER_EVENT.equals(rows.get(0).eventType())) {
                    markerInsertAttempts.incrementAndGet();
                }
                throw wrapped("poison row", "22P02");
            }
            inserted.addAll(rows);
        }

        @Override
        public java.util.Optional<Integer> findMaxTurn(final String workflowId) {
            return java.util.Optional.of(4);
        }

        private static org.springframework.dao.DataAccessResourceFailureException wrapped(
                final String message, final String sqlState) {
            SQLException cause = new SQLException(message, sqlState);
            return new org.springframework.dao.DataAccessResourceFailureException(message, cause);
        }
    }
}

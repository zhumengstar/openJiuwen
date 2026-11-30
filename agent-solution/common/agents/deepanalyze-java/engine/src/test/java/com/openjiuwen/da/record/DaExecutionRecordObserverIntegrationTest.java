/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.ownstore.DaAgentSkillStore;
import com.openjiuwen.da.ownstore.DaSessionMemoryRepo;
import com.openjiuwen.da.ownstore.DaWorkflowLogRepo;
import com.openjiuwen.da.ownstore.DaWorkflowLogRow;
import com.openjiuwen.da.ownstore.DaWorkflowRepo;
import com.openjiuwen.da.ownstore.DaWorkflowStart;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 记录链集成测试（L2 §7.4 DaExecutionRecordObserverIntegrationTest 承载）：
 * chunk 映射（event_type/turn）、a2a_task_id/会话落键（tenant 维由记账面
 * 承载——workflows/workflow_logs/session_memory 无 tenant 列为已登记
 * parity 出入）、会话记忆消费与 <b>记录失败不影响执行</b>（L2 §7.1 承诺
 * 「执行线程全程零 DB I/O；记录写失败不影响任务完成」的回归防线）。
 * 仓储经桩承载。
 *
 * @since 0.1.4
 */
public class DaExecutionRecordObserverIntegrationTest {
    private static final long AWAIT_MS = 10_000L;

    /**
     * 闭环：factory.wrap 建链（started 落键 taskId/会话/租户）→ chunk 流
     * （事件行映射 turn/event_type、compression_state 消费摘要）→ onComplete
     * （终态 completed）——下游转发先于记录、全部落库。
     *
     * @throws Exception 等待中断
     */
    @Test
    void recordChain_mapsChunksAndLandsTerminalState() throws Exception {
        RecordingWorkflowRepo workflowRepo = new RecordingWorkflowRepo();
        RecordingLogRepo logRepo = new RecordingLogRepo();
        RecordingMemoryRepo memoryRepo = new RecordingMemoryRepo();
        RecordingSkillStore skillStore = new RecordingSkillStore();
        DaExecutionRecordWriter writer = new DaExecutionRecordWriter(logRepo, new DaRecordCounters(),
                new DaExecutionRecordWriter.Limits(100, 10, 10, 50));
        DaRecordingObserverFactory factory = new DaRecordingObserverFactory(
                writer, new DaChunkEventMapper(), workflowRepo, memoryRepo,
                skillStore, true, "da.run.tenant_id", "da.run.task_id");
        CollectingObserver downstream = new CollectingObserver();
        try {
            ServeRequest request = new ServeRequest();
            request.getMetadata().put("runtime.parentTaskId", "a2a-task-1");
            request.getMetadata().put("da.run.tenant_id", "tenant-x");
            request.setConversationId("sess-9");
            QueryStreamObserver wrapped = factory.wrap(downstream, request);
            wrapped.onNext(chunk("llm_output", 1, "hello "));
            wrapped.onNext(chunk("tool_call", 2, Map.of("tool_name", "kb_search")));
            wrapped.onNext(chunk("llm_output", 3, "world"));
            wrapped.onNext(chunk("answer", 4, "final answer"));
            wrapped.onNext(chunk("context.compression_state", 5,
                    Map.of("summary", "会话摘要", "after", Map.of("tokens", 42))));
            wrapped.onComplete();
            assertThat(downstream.chunks).hasSize(5);
            assertThat(downstream.completed).isTrue();
            await(() -> !workflowRepo.terminals.isEmpty());
            // started 落键：taskId（A2A 路径）＋会话＋固化行 id
            assertThat(workflowRepo.starts).hasSize(1);
            assertThat(workflowRepo.starts.get(0).get(1)).isEqualTo("sess-9");
            assertThat(workflowRepo.starts.get(0).get(2)).isEqualTo("a2a-task-1");
            // 事件行映射：event_type=index 承载、turn=chunk index、同一 workflow
            String workflowId = workflowRepo.starts.get(0).get(0);
            List<String> types = logRepo.inserted.stream()
                    .map(DaWorkflowLogRow::eventType).toList();
            assertThat(types).containsExactly("llm_output", "tool_call", "llm_output", "answer");
            assertThat(logRepo.inserted).allSatisfy(row ->
                    assertThat(row.workflowId()).isEqualTo(workflowId));
            assertThat(logRepo.inserted.get(0).turn()).isEqualTo(1);
            // 会话记忆：compression_state 消费摘要（消毒面在 mapper/repo）
            await(() -> !memoryRepo.upserts.isEmpty());
            assertThat(memoryRepo.upserts.get(0).get(0)).isEqualTo("sess-9");
            assertThat(memoryRepo.upserts.get(0).get(1)).isEqualTo("会话摘要");
            // 终态：completed＋累积终答；无 skill_invoke chunk → 遥测零触发
            assertThat(workflowRepo.terminals.get(0).get(1)).isEqualTo("completed");
            assertThat(skillStore.bumped).isEmpty();
        } finally {
            writer.shutdown(2_000L);
        }
    }

    /**
     * 记录失败不影响执行（L2 §7.1 关键承诺）：记录面全程瞬态失败（writer
     * 原位重试阻塞），下游 chunk 流与 onComplete 不受任何影响——执行面
     * 与记录面完全解耦的回归防线。
     *
     * @throws Exception 等待中断
     */
    @Test
    void recordPlaneTotalFailure_doesNotAffectExecution() throws Exception {
        RecordingWorkflowRepo workflowRepo = new RecordingWorkflowRepo();
        FailingLogRepo logRepo = new FailingLogRepo();
        RecordingMemoryRepo memoryRepo = new RecordingMemoryRepo();
        DaExecutionRecordWriter writer = new DaExecutionRecordWriter(logRepo, new DaRecordCounters(),
                new DaExecutionRecordWriter.Limits(100, 10, 10, 50));
        DaRecordingObserverFactory factory = new DaRecordingObserverFactory(
                writer, new DaChunkEventMapper(), workflowRepo, memoryRepo,
                new RecordingSkillStore(), true, "da.run.tenant_id", "da.run.task_id");
        CollectingObserver downstream = new CollectingObserver();
        try {
            QueryStreamObserver wrapped = factory.wrap(downstream, new ServeRequest());
            for (int i = 0; i < 20; i++) {
                wrapped.onNext(chunk("llm_output", i, "payload-" + i));
            }
            wrapped.onComplete();
            // 执行面：全部转发、正常完成——记录面死了也不传导
            assertThat(downstream.chunks).hasSize(20);
            assertThat(downstream.completed).isTrue();
            // 记录面：writer 在首批上原位重试（零落库），执行线程零阻塞零异常
            assertThat(logRepo.inserted).isEmpty();
            await(() -> logRepo.attempts.get() > 0);
        } finally {
            writer.shutdown(2_000L);
        }
    }

    /**
     * __interaction__ 内层词表归一（R2c）：canonical interaction——淘汰归属
     * 随之归受护级（同一语义一个记录身份，不随传输形态分叉）。
     *
     * @throws Exception 等待中断
     */
    @Test
    void innerInteractionChunk_normalizedToCanonicalEventType() throws Exception {
        RecordingLogRepo logRepo = new RecordingLogRepo();
        DaExecutionRecordWriter writer = new DaExecutionRecordWriter(
                logRepo, new DaRecordCounters(),
                new DaExecutionRecordWriter.Limits(100, 10, 10, 50));
        DaRecordingObserverFactory factory = new DaRecordingObserverFactory(
                writer, new DaChunkEventMapper(), new RecordingWorkflowRepo(),
                new RecordingMemoryRepo(), new RecordingSkillStore(),
                true, "da.run.tenant_id", "da.run.task_id");
        try {
            com.openjiuwen.service.spec.spi.QueryStreamObserver wrapped =
                    factory.wrap(new CollectingObserver(), new ServeRequest());
            wrapped.onNext(chunk("__interaction__", 1, Map.of("question", "继续？")));
            wrapped.onComplete();
            await(() -> !logRepo.inserted.isEmpty());
            assertThat(logRepo.inserted.stream()
                    .filter(r -> "interaction".equals(r.eventType())).count()).isEqualTo(1);
            assertThat(logRepo.inserted.stream()
                    .filter(r -> "__interaction__".equals(r.eventType())).count()).isZero();
        } finally {
            writer.shutdown(2_000L);
        }
    }

    private static QueryChunk chunk(final String type, final int index, final Object payload) {
        return new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("type", type,
                "index", index, "payload", payload));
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
     * 下游观察者采集（执行面代言人——收到什么、何时完成）。
     */
    private static final class CollectingObserver implements QueryStreamObserver {
        private final List<QueryChunk> chunks = new CopyOnWriteArrayList<>();

        private volatile boolean completed;

        @Override
        public void onNext(final QueryChunk chunk) {
            chunks.add(chunk);
        }

        @Override
        public void onError(final Throwable error) {
            throw new AssertionError("execution plane must not see errors", error);
        }

        @Override
        public void onComplete() {
            completed = true;
        }
    }

    /**
     * workflows 仓储桩（started/终态参数采集）。
     */
    private static final class RecordingWorkflowRepo extends DaWorkflowRepo {
        private final List<List<String>> starts = new CopyOnWriteArrayList<>();

        private final List<List<String>> terminals = new CopyOnWriteArrayList<>();

        private RecordingWorkflowRepo() {
            super(new DriverManagerDataSource());
        }

        @Override
        public void insertStarted(final DaWorkflowStart row) {
            starts.add(Arrays.asList(row.workflowId(), row.sessionId(), row.a2aTaskId(),
                    row.teamName(), row.mode()));
        }

        @Override
        public void updateTerminal(final String workflowId, final String status,
                final String resultJson, final String error) {
            terminals.add(Arrays.asList(workflowId, status, resultJson, error));
        }
    }

    /**
     * 日志仓储桩（落库行采集）。
     */
    private static final class RecordingLogRepo extends DaWorkflowLogRepo {
        private final List<DaWorkflowLogRow> inserted = new CopyOnWriteArrayList<>();

        private RecordingLogRepo() {
            super(new DriverManagerDataSource());
        }

        @Override
        public void batchInsert(final List<DaWorkflowLogRow> rows) {
            inserted.addAll(rows);
        }

        @Override
        public java.util.Optional<Integer> findMaxTurn(final String workflowId) {
            return inserted.stream()
                    .filter(row -> workflowId.equals(row.workflowId()))
                    .map(DaWorkflowLogRow::turn)
                    .filter(turn -> turn != null)
                    .max(Integer::compareTo);
        }
    }

    /**
     * 永瞬态失败日志仓储桩（记录面全死场景承载）。
     */
    private static final class FailingLogRepo extends DaWorkflowLogRepo {
        private final List<DaWorkflowLogRow> inserted = new CopyOnWriteArrayList<>();

        private final AtomicInteger attempts = new AtomicInteger(0);

        private FailingLogRepo() {
            super(new DriverManagerDataSource());
        }

        @Override
        public void batchInsert(final List<DaWorkflowLogRow> rows) {
            attempts.incrementAndGet();
            throw new org.springframework.dao.DataAccessResourceFailureException(
                    "scripted transient failure",
                    new SQLException("scripted transient failure", "08001"));
        }
    }

    /**
     * 会话记忆仓储桩（upsert 参数采集——enqueuedAt 单调守卫面）。
     */
    private static final class RecordingMemoryRepo extends DaSessionMemoryRepo {
        private final List<List<Object>> upserts = new CopyOnWriteArrayList<>();

        private RecordingMemoryRepo() {
            super(new DriverManagerDataSource());
        }

        @Override
        public void upsert(final String sessionId, final String content,
                final Integer tokenCount, final Instant enqueuedAt) {
            upserts.add(Arrays.asList(sessionId, content, tokenCount, enqueuedAt));
        }
    }

    /**
     * 技能仓储桩（遥测面占位——skill_invoke 不在本测试流中）。
     */
    private static final class RecordingSkillStore extends DaAgentSkillStore {
        private final List<String> bumped = new CopyOnWriteArrayList<>();

        private RecordingSkillStore() {
            super(new DriverManagerDataSource());
        }

        @Override
        public void bumpUsageIfResolved(final String name) {
            bumped.add(name);
        }
    }
}

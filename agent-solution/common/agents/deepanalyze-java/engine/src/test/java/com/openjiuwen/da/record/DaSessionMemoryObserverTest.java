/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.ownstore.DaSessionMemoryRepo;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * DaRecordingObserver 的会话记忆消费单测（L2 §7.4 DaSessionMemoryObserver
 * 承载面）：compression_state 消费（summary/compact_summary 判空链、after
 * 为 null 时 tokenCount 缺省）、机制未启用零产出、单调守卫时间轴＝入队
 * 时刻。observer 链与终态面由 DaExecutionRecordObserverIntegrationTest
 * 承载。
 *
 * @since 0.1.4
 */
public class DaSessionMemoryObserverTest {
    private CapturingWriter writer;

    /**
     * 关停桩 writer 后台线程。
     */
    @AfterEach
    void shutDownWriter() {
        if (writer != null) {
            writer.shutdown(500L);
        }
    }

    /**
     * compression_state 消费：summary 优先、compact_summary 回落、
     * after.tokens 进 tokenCount、upsert 携带入队时刻（单调守卫时间轴）。
     *
     * @throws Exception op 执行或等待中断
     */
    @Test
    void compressionState_consumedWithEnqueuedTimestamp() throws Exception {
        writer = new CapturingWriter();
        DaRecordingObserver observer = newObserver(true);
        observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", DaChunkEventMapper.COMPRESSION_STATE_TYPE,
                "index", 9,
                "payload", Map.of("summary", "摘要A", "after", Map.of("tokens", 42)))));
        assertThat(writer.ops).hasSize(1);
        RecordingMemoryRepo memoryRepo = writer.memoryRepo;
        Thread.sleep(5L);
        Instant preExecute = Instant.now();
        writer.ops.get(0).execute();
        assertThat(memoryRepo.upserts).hasSize(1);
        assertThat(memoryRepo.upserts.get(0).get(1)).isEqualTo("摘要A");
        assertThat(memoryRepo.upserts.get(0).get(2)).isEqualTo(42);
        Object timestamp = memoryRepo.upserts.get(0).get(3);
        // !767 实测：isInstanceOf 守卫＋cast 仍被 flag——模式匹配零 cast
        if (!(timestamp instanceof Instant enqueuedAt)) {
            throw new AssertionError("enqueuedAt 应为入队时刻 Instant: " + timestamp);
        }
        // 单调守卫时间轴：入队时刻严格早于执行时刻（捕获在入队、非写库时）
        assertThat(enqueuedAt.isBefore(preExecute)).isTrue();
    }

    /**
     * after 为 null 或缺 tokens：tokenCount 缺省（null）不炸；summary 缺失
     * 走 compact_summary；两者皆空零产出。
     *
     * @throws Exception op 执行或等待中断
     */
    @Test
    void nullAfterAndBlankSummary_safeDefaults() throws Exception {
        writer = new CapturingWriter();
        DaRecordingObserver observer = newObserver(true);
        Map<String, Object> payloadWithNullAfter = new java.util.HashMap<>();
        payloadWithNullAfter.put("compact_summary", "紧凑摘要");
        payloadWithNullAfter.put("after", null);
        observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", DaChunkEventMapper.COMPRESSION_STATE_TYPE,
                "index", 9, "payload", payloadWithNullAfter)));
        observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", DaChunkEventMapper.COMPRESSION_STATE_TYPE,
                "index", 10,
                "payload", Map.of("other", "x"))));
        assertThat(writer.ops).hasSize(1);
        writer.ops.get(0).execute();
        assertThat(writer.memoryRepoUpsertTokenCount()).isEmpty();
    }

    /**
     * 机制未启用（session-memory-enabled=false）：compression_state 不入队
     * （零产出）。
     */
    @Test
    void disabledMechanism_zeroOutput() {
        writer = new CapturingWriter();
        DaRecordingObserver observer = newObserver(false);
        observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", DaChunkEventMapper.COMPRESSION_STATE_TYPE,
                "index", 9,
                "payload", Map.of("summary", "摘要"))));
        assertThat(writer.ops).isEmpty();
    }

    private DaRecordingObserver newObserver(final boolean memoryEnabled) {
        return new DaRecordingObserver(new NoopDownstream(), writer, new DaChunkEventMapper(),
                null, writer.memoryRepo,
                new DaTaskCtx("task-1", "sess-1", "tenant-a"), "wf-1",
                null, memoryEnabled);
    }

    /**
     * 采集桩（捕获记忆 upsert op；workflowRepo 空值——本测试不走终态面）。
     */
    private static final class CapturingWriter extends DaExecutionRecordWriter {
        private final List<NonDroppableOp> ops = new CopyOnWriteArrayList<>();

        private final RecordingMemoryRepo memoryRepo = new RecordingMemoryRepo();

        private CapturingWriter() {
            super(new NoopLogRepo(), new DaRecordCounters(),
                    new DaExecutionRecordWriter.Limits(100, 10, 1, 50));
        }

        private java.util.Optional<Object> memoryRepoUpsertTokenCount() {
            return memoryRepo.upserts.isEmpty()
                    ? java.util.Optional.empty()
                    : java.util.Optional.ofNullable(memoryRepo.upserts.get(0).get(2));
        }

        @Override
        public void enqueueNonDroppable(final NonDroppableOp op, final String tenantId,
                final String workflowId) {
            ops.add(op);
        }
    }

    /**
     * 会话记忆仓储桩（upsert 参数采集）。
     */
    private static final class RecordingMemoryRepo extends DaSessionMemoryRepo {
        private final List<List<Object>> upserts = new CopyOnWriteArrayList<>();

        private RecordingMemoryRepo() {
            super(new org.springframework.jdbc.datasource.DriverManagerDataSource());
        }

        @Override
        public void upsert(final String sessionId, final String content,
                final Integer tokenCount, final Instant enqueuedAt) {
            upserts.add(java.util.Arrays.asList(sessionId, content, tokenCount, enqueuedAt));
        }
    }

    /**
     * 空转下游观察者。
     */
    private static final class NoopDownstream implements QueryStreamObserver {
        @Override
        public void onNext(final QueryChunk chunk) {
        }

        @Override
        public void onError(final Throwable error) {
        }

        @Override
        public void onComplete() {
        }
    }

    /**
     * 空转日志仓储。
     */
    private static final class NoopLogRepo extends com.openjiuwen.da.ownstore.DaWorkflowLogRepo {
        private NoopLogRepo() {
            super(new org.springframework.jdbc.datasource.DriverManagerDataSource());
        }
    }
}

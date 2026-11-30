/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import com.openjiuwen.da.ownstore.DaSessionMemoryRepo;
import com.openjiuwen.da.ownstore.DaWorkflowRepo;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * 记录装饰观察者（FEAT-069 §3.2/§3.3）——先转发后记录（下游翻译泵/
 * A2A 链零影响）；事件行入可丢弃通道，压缩摘要入免丢弃通道，终态两笔
 * 走免丢弃幂等操作（started 行 id 在 wrap 时固化，重试安全）。
 *
 * <p>记录面全部入队不阻塞、无 DB I/O——执行面契约由
 * {@link DaExecutionRecordWriter} 承载。</p>
 *
 * @since 0.1.4
 */
public class DaRecordingObserver implements QueryStreamObserver {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaRecordingObserver.class);

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private static final String SUMMARY_KEY = "summary";

    private static final String COMPACT_SUMMARY_KEY = "compact_summary";

    private final QueryStreamObserver downstream;

    private final DaExecutionRecordWriter writer;

    private final DaChunkEventMapper mapper;

    private final DaWorkflowRepo workflowRepo;

    private final DaSessionMemoryRepo sessionMemoryRepo;

    private final DaTaskCtx taskCtx;

    private final String workflowId;

    private final DaSkillUsageRecorder skillUsageRecorder;

    private final boolean sessionMemoryEnabled;

    private final StringBuilder answerAccumulator = new StringBuilder();

    /**
     * 构造装饰观察者（经 DaRecordingObserverFactory 建立并已 enqueue
     * started 操作）。
     *
     * @param downstream 下游观察者
     * @param writer 记录写者
     * @param mapper chunk 映射器
     * @param workflowRepo workflows 仓储
     * @param sessionMemoryRepo session_memory 仓储
     * @param taskCtx 任务上下文
     * @param workflowId 已固化的 workflows 行 id
     * @param skillUsageRecorder 技能调用遥测（可 null）
     * @param sessionMemoryEnabled 会话记忆写开关
     */
    DaRecordingObserver(final QueryStreamObserver downstream, final DaExecutionRecordWriter writer,
            final DaChunkEventMapper mapper, final DaWorkflowRepo workflowRepo,
            final DaSessionMemoryRepo sessionMemoryRepo, final DaTaskCtx taskCtx,
            final String workflowId, final DaSkillUsageRecorder skillUsageRecorder,
            final boolean sessionMemoryEnabled) {
        this.downstream = downstream;
        this.skillUsageRecorder = skillUsageRecorder;
        this.sessionMemoryEnabled = sessionMemoryEnabled;
        this.writer = writer;
        this.mapper = mapper;
        this.workflowRepo = workflowRepo;
        this.sessionMemoryRepo = sessionMemoryRepo;
        this.taskCtx = taskCtx;
        this.workflowId = workflowId;
    }

    /**
     * chunk 先转发后记录：事件行入可丢弃通道；压缩状态入会话记忆免丢弃
     * 操作（蛇形键判空——after 段可为 null）。
     *
     * @param chunk 规范化 chunk
     */
    @Override
    public void onNext(final QueryChunk chunk) {
        downstream.onNext(chunk);
        // 总守卫经 FutureTask 桥（异常封装 ExecutionException——捕获面不落
        // 基类）；记录面任何失败不传导执行面
        java.util.concurrent.FutureTask<Void> record = new java.util.concurrent.FutureTask<>(() -> {
            accumulateAnswer(chunk);
            mapper.map(chunk, workflowId)
                    .ifPresent(row -> writer.enqueueLog(row, taskCtx.tenantId()));
            recordSessionMemory(chunk);
            if (skillUsageRecorder != null) {
                skillUsageRecorder.onChunk(chunk);
            }
        }, null);
        record.run();
        try {
            record.get();
        } catch (java.util.concurrent.ExecutionException ex) {
            LOGGER.debug("record enqueue skipped: {}", ex.getCause().getMessage());
        } catch (InterruptedException ex) {
            LOGGER.debug("record enqueue interrupted: {}", ex.getMessage());
        }
    }

    private void recordSessionMemory(final QueryChunk chunk) {
        if (!sessionMemoryEnabled
                || !mapper.innerType(chunk).filter(DaChunkEventMapper.COMPRESSION_STATE_TYPE::equals)
                .isPresent() || !(chunk.getData() instanceof Map<?, ?> data)) {
            return;
        }
        Object payload = data.get("payload");
        if (!(payload instanceof Map<?, ?> payloadMap)) {
            return;
        }
        java.util.Optional<String> content = readSummary(payloadMap);
        if (content.isEmpty() || content.get().isBlank()) {
            return;
        }
        String safe = DaChunkEventMapper.sanitize(content.get()).orElse(null);
        Integer tokenCount = readTokenCount(payloadMap).orElse(null);
        // 单调守卫时间轴＝入队时刻（L2 §3.3——绑定写库时刻会让滞留旧写
        // 的 EXCLUDED 时刻反而更新、谓词恒真、守卫失效）
        java.time.Instant enqueuedAt = java.time.Instant.now();
        writer.enqueueNonDroppable(
                () -> sessionMemoryRepo.upsert(taskCtx.sessionId(), safe, tokenCount, enqueuedAt),
                taskCtx.tenantId(), workflowId);
    }

    private static java.util.Optional<String> readSummary(final Map<?, ?> payload) {
        if (payload.get(SUMMARY_KEY) instanceof String summary && !summary.isBlank()) {
            return java.util.Optional.of(summary);
        }
        if (payload.get(COMPACT_SUMMARY_KEY) instanceof String compact && !compact.isBlank()) {
            return java.util.Optional.of(compact);
        }
        return java.util.Optional.empty();
    }

    private static java.util.Optional<Integer> readTokenCount(final Map<?, ?> payload) {
        Object after = payload.get("after");
        if (after instanceof Map<?, ?> afterMap && afterMap.get("tokens") instanceof Number tokens) {
            return java.util.Optional.of(tokens.intValue());
        }
        return java.util.Optional.empty();
    }

    /**
     * 异常收尾：先转发，终态 failed 入免丢弃通道。
     *
     * @param error 失败原因
     */
    @Override
    public void onError(final Throwable error) {
        downstream.onError(error);
        finish("failed", null, DaChunkEventMapper.sanitize(
                error == null ? "unknown" : String.valueOf(error.getMessage())).orElse(null));
    }

    /**
     * 完成收尾：先转发，终态 completed 入免丢弃通道。
     */
    @Override
    public void onComplete() {
        downstream.onComplete();
        String answer = answerAccumulator.length() == 0 ? null
                : answerAccumulator.toString();
        finish("completed", answer, null);
    }

    private void accumulateAnswer(final QueryChunk chunk) {
        if (!mapper.innerType(chunk).filter("answer"::equals).isPresent()
                || !(chunk.getData() instanceof Map<?, ?> data) || data.get("payload") == null) {
            return;
        }
        // 生产者 answer 载荷可能是 Map（{result_type, output}——core ReActAgent 词
        // 汇）或标量——统一 JSON 化（raw toString 违 JSONB 22P02 会连累终态写）
        answerAccumulator.setLength(0);
        answerAccumulator.append(toJson(data.get("payload")));
    }

    private static String toJson(final Object payload) {
        try {
            return MAPPER.writeValueAsString(DaChunkEventMapper.sanitizeTree(payload));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            return "\"\"";
        }
    }

    private void finish(final String status, final String resultJson, final String error) {
        writer.enqueueNonDroppable(() -> workflowRepo.updateTerminal(workflowId, status,
                resultJson, error), taskCtx.tenantId(), workflowId);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import com.openjiuwen.core.session.SessionContextHolder;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * Writes {@code openjiuwen.task.id}（当前执行所属 Task 的标识）onto chain spans at start time. The
 * task id comes from the batch-2 {@link TraceContextCarrier} 的 currentRunId
 * （{@code {taskId}#{roundSeq}} 的 taskId 段，即第一个 {@code #} 之前的部分），由执行树装饰器
 * 开轮时回填。
 *
 * <p>carrier 为 Supplier 惰性解析：trajectory.link 未启用（或 V-8 关闭）时供应商返回
 * null，本处理器退化为 no-op——OTel 与 trajectory 两批可独立启停。取值缺失时（无 carrier、
 * 无会话、无 currentRunId）不写该键，保持「缺省不产生键」语义。
 *
 * @since 2026-10-20
 */
public final class TaskIdSpanProcessor implements SpanProcessor {
    static final AttributeKey<String> TASK_ID = AttributeKey.stringKey("openjiuwen.task.id");
    private static final Logger LOGGER = LoggerFactory.getLogger(TaskIdSpanProcessor.class);
    private static final String CHAIN_PREFIX = "chain.";
    private static final char TASK_ID_SEPARATOR = '#';

    private final Supplier<TraceContextCarrier> carrierSupplier;

    /**
     * Creates the processor.
     *
     * @param carrierSupplier lazy carrier supplier (may yield null when trajectory is off)
     */
    public TaskIdSpanProcessor(Supplier<TraceContextCarrier> carrierSupplier) {
        this.carrierSupplier = carrierSupplier;
    }

    @Override
    public void onStart(Context parentContext, ReadWriteSpan span) {
        try {
            writeTaskId(parentContext, span);
        } catch (IllegalArgumentException | IllegalStateException | NullPointerException
                | ClassCastException | UnsupportedOperationException e) {
            LOGGER.warn("otel span processor TaskIdSpanProcessor failed; ignoring telemetry enrichment: {}",
                    e.getClass().getSimpleName());
        }
    }

    private void writeTaskId(Context parentContext, ReadWriteSpan span) {
        if (!span.getName().startsWith(CHAIN_PREFIX)) {
            return;
        }
        TraceContextCarrier carrier = (parentContext != null
                && Boolean.TRUE.equals(parentContext.get(TurnIndexSpanProcessor.HOSTED_OBSERVATION)))
                ? parentContext.get(TurnIndexSpanProcessor.LOCAL_CARRIER) : carrierSupplier.get();
        if (carrier == null) {
            return;
        }
        String sessionId = SessionContextHolder.resolveSessionId(SessionContextHolder.getCurrentSession());
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        Optional<String> runId = carrier.find(sessionId)
                .flatMap(TraceContextCarrier.Entry::getCurrentRunId);
        if (runId.isEmpty()) {
            return;
        }
        String taskId = taskIdOf(runId.get());
        if (taskId == null || taskId.isBlank()) {
            return;
        }
        span.setAttribute(TASK_ID, taskId);
    }

    private static String taskIdOf(String runId) {
        int hash = runId.indexOf(TASK_ID_SEPARATOR);
        return hash < 0 ? runId : runId.substring(0, hash);
    }

    @Override
    public void onEnd(ReadableSpan span) {
        // task id is written entirely at span start time; nothing to do on end.
    }

    @Override
    public boolean isStartRequired() {
        return true;
    }

    @Override
    public boolean isEndRequired() {
        return false;
    }
}

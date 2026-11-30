/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import com.openjiuwen.agents.toolguardrail.audit.GuardrailAuditListener;
import com.openjiuwen.agents.toolguardrail.audit.GuardrailDecisionRecord;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.UncheckedIOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The runtime's single inbound point for guardrail decision summaries.
 *
 * <p>Three steps, in this order and no other: read the runtime identity, build the record, enqueue.
 * <b>The read has to happen before this method returns.</b> The guardrail calls back synchronously
 * on the thread running the tool call, and the identity lives in that thread's context; a
 * dispatcher that enqueued first and resolved identity on the delivery thread would record empty
 * identifiers on every row, which is exactly how the previous host-side implementation behaved.</p>
 *
 * <p>A single delivery thread keeps records ordered, and the queue is unbounded because a full
 * queue must never block a tool call. The sink's failures are contained here: an audit problem
 * cannot be allowed to change a permission decision or stop an execution.</p>
 *
 * @since 0.1.1
 */
public class GuardrailAuditDispatcher implements GuardrailAuditListener, AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(GuardrailAuditDispatcher.class);

    private final GuardrailAuditIdentity identity;

    private final GuardrailAuditSink sink;

    private final ExecutorService worker;

    /**
     * Creates the dispatcher.
     *
     * @param identity identity resolver, read on the calling thread
     * @param sink where records land
     * @since 0.1.1
     */
    public GuardrailAuditDispatcher(GuardrailAuditIdentity identity, GuardrailAuditSink sink) {
        this.identity = identity;
        this.sink = sink;
        this.worker = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
                GuardrailAuditDispatcher::auditThread);
    }

    private static Thread auditThread(Runnable runnable) {
        Thread thread = Executors.defaultThreadFactory().newThread(runnable);
        thread.setName("guardrail-audit");
        thread.setDaemon(true);
        thread.setUncaughtExceptionHandler((failedThread, error) ->
                LOGGER.error("Guardrail audit worker {} died on an uncaught error", failedThread.getName(), error));
        return thread;
    }

    @Override
    public void onDecision(GuardrailDecisionRecord decision) {
        RuntimeGuardrailAuditRecord record = enrich(decision);
        try {
            worker.execute(() -> deliver(record));
        } catch (RejectedExecutionException e) {
            LOGGER.warn("Guardrail audit record dropped, the audit worker is unavailable: {}", decision);
        }
    }

    /**
     * Reads the runtime identity and pairs it with the decision.
     *
     * @param decision guardrail summary
     * @return runtime record; identity fields the resolver could not produce are empty
     * @since 0.1.1
     */
    private RuntimeGuardrailAuditRecord enrich(GuardrailDecisionRecord decision) {
        GuardrailAuditIdentity.Fields fields;
        try {
            fields = identity.resolve();
        } catch (IllegalStateException | IllegalArgumentException | NullPointerException e) {
            // The ways a context read realistically fails: nothing bound on this thread, a
            // half-built context, a malformed identifier. A record without identity is degraded;
            // no record at all is a hole in the evidence, so degrade rather than propagate.
            // Anything outside this set is not an expected context failure and is left to escape:
            // the guardrail wraps every listener call, so it surfaces as a warning there instead
            // of being quietly downgraded here.
            LOGGER.warn("Guardrail audit identity could not be resolved: {}", e.getMessage());
            fields = GuardrailAuditIdentity.Fields.EMPTY;
        }
        return new RuntimeGuardrailAuditRecord(decision, fields.tenantId(), fields.traceId(), fields.taskId(),
                fields.runtimeId(), fields.clientRef(), fields.conversationId());
    }

    private void deliver(RuntimeGuardrailAuditRecord record) {
        try {
            sink.write(record);
        } catch (IllegalStateException | IllegalArgumentException | NullPointerException
                | UncheckedIOException e) {
            // Caught to name the record that failed, which the generic handler cannot do. The
            // isolation itself does not depend on this: delivery already runs off the tool-call
            // thread, so anything else a sink throws ends at the worker's uncaught handler and
            // still cannot reach a permission decision or an execution.
            LOGGER.warn("Guardrail audit sink failed for {}: {}", record.decision(), e.getMessage());
        }
    }

    @Override
    public void close() {
        worker.shutdown();
    }
}

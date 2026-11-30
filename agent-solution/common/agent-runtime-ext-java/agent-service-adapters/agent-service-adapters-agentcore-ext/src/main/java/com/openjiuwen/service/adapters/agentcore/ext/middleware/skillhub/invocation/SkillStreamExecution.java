/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.operator.OperatorStream;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubCloseables;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps Runner's consumer-side postRun behind the actual stream producer's terminal frame.
 * Core 0.1.17's PostRunIterator otherwise closes the session immediately after requesting cancellation.
 *
 * @since 2026-10-23
 */
public final class SkillStreamExecution {
    private static final Logger LOG = LoggerFactory.getLogger(SkillStreamExecution.class);
    private static final String WORKER_USAGE = SkillStreamExecution.class.getName() + ".workerUsage";
    private static final WeakIdentityMap<BaseAgent, WorkerTracker> WORKERS = new WeakIdentityMap<>();

    private SkillStreamExecution() {
    }

    /**
     * The synchronous surface also waits for task-loop children after outer completion/timeout.
     *
     * @param actual agent that runs the task
     * @param inputs task inputs handed to the agent
     * @param session agent session of the request
     * @param inherited invocation context whose lifetime this call extends
     * @return agent result, produced while the usage is still held
     */
    public static Object invoke(
            Object actual, Map<String, Object> inputs, Object session,
            SkillInvocationGuard.InvocationContext inherited) {
        Object identity = actual instanceof DeepAgent deep ? deep.getAgent() : actual;
        if (!(identity instanceof BaseAgent base)) {
            throw new IllegalArgumentException("Protected skill invocations require BaseAgent or DeepAgent");
        }
        try (var retained = new SkillInvocationGuard().begin(identity, inherited)) {
            WorkerProtection workerProtection = protectWorkerInvocations(base, retained.context());
            try {
                Runnable awaitDispatched = SkillDeepAgentExecution.protect(actual, retained.context());
                WorkerTracker workers = WORKERS.computeIfAbsent(base, WorkerTracker::new);
                int baseline = workers.active();
                try {
                    return Runner.runAgent(actual, inputs, session, null);
                } finally {
                    awaitDispatched.run();
                    workers.awaitChildren(baseline);
                }
            } finally {
                workerProtection.close();
            }
        }
    }

    /**
     * Wraps a Core stream so the invocation keeps its directory and Agent usage until the last
     * frame is delivered.
     *
     * @param actual agent that produces the stream
     * @param inputs task inputs handed to the agent
     * @param session agent session of the request
     * @param modes stream modes requested by the transport
     * @param inherited invocation usage whose lifetime the stream extends
     * @return iterator that releases the usage after its final frame
     */
    public static Iterator<Object> run(
            Object actual, Map<String, Object> inputs, Object session, List<StreamMode> modes,
            SkillInvocationGuard.InvocationContext inherited) {
        Object identity = actual instanceof DeepAgent deep ? deep.getAgent() : actual;
        if (!(identity instanceof BaseAgent base)) {
            throw new IllegalArgumentException("Protected skill streams require BaseAgent or DeepAgent");
        }
        var retained = new SkillInvocationGuard().begin(base, inherited);
        WorkerProtection workerProtection;
        Runnable awaitDispatched;
        try {
            workerProtection = protectWorkerInvocations(base, retained.context());
            awaitDispatched = SkillDeepAgentExecution.protect(actual, retained.context());
        } catch (RuntimeException | Error failure) {
            retained.close();
            throw failure;
        }
        WorkerTracker workers = WORKERS.computeIfAbsent(base, WorkerTracker::new);
        var wrapper = new StreamAgent(actual, retained, workerProtection, workers, workers.active(), awaitDispatched);
        try {
            return Runner.runAgentStreaming(wrapper, inputs, session, null, modes);
        } catch (RuntimeException | Error failure) {
            wrapper.cancelBeforeStart();
            throw failure;
        }
    }

    /**
     * DeepAgent can finish its outer loop on a completion timeout while its inner ReAct worker is
     * still active. Each inner invoke therefore also owns usage until its last after-invoke hook.
     * The before hook is in Core's local hook chain; the after hook is in its subsequent instance
     * chain, so business callbacks on either chain cannot outlive the protected resource usage.
     *
     * @param agent inner ReAct agent whose worker hooks need protection
     * @param invocation explicit context inherited by every worker
     * @return protection whose rails are unregistered after the last worker
     */
    private static WorkerProtection protectWorkerInvocations(
            BaseAgent agent, SkillInvocationGuard.InvocationContext invocation) {
        BeforeWorkerUsage before = new BeforeWorkerUsage(invocation);
        AfterWorkerUsage after = new AfterWorkerUsage();
        agent.registerRail(before).toCompletableFuture().join();
        agent.registerInstanceRail(after).toCompletableFuture().join();
        return new WorkerProtection(agent, before, after);
    }

    private static final class WorkerProtection implements AutoCloseable {
        private final BaseAgent agent;
        private final BeforeWorkerUsage before;
        private final AfterWorkerUsage after;
        private boolean closed;

        private WorkerProtection(BaseAgent agent, BeforeWorkerUsage before, AfterWorkerUsage after) {
            this.agent = agent;
            this.before = before;
            this.after = after;
        }

        @Override
        public synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            agent.unregisterRail(before).toCompletableFuture().join();
            agent.unregisterInstanceRail(after).toCompletableFuture().join();
        }
    }

    /**
     * Rail installed before an inner worker starts, so the worker inherits the invocation context.
     *
     * @since 2026-10-23
     */
    public static final class BeforeWorkerUsage extends AgentRail {
        private final SkillInvocationGuard.InvocationContext invocation;

        /**
         * Registers the rail at the head of Core's local hook chain with the highest priority.
         *
         * @param invocation explicit context owned by the enclosing invocation
         */
        public BeforeWorkerUsage(SkillInvocationGuard.InvocationContext invocation) {
            this.invocation = Objects.requireNonNull(invocation, "invocation");
            setPriority(Integer.MAX_VALUE);
        }

        @Override
        public void beforeInvoke(AgentCallbackContext context) {
            if (context.getExtra().containsKey(WORKER_USAGE)) {
                return;
            }
            var worker = invocation.retain(context.getAgent());
            WorkerTracker workers = WORKERS.computeIfAbsent(context.getAgent(), WorkerTracker::new);
            workers.enter();
            context.getExtra().put(WORKER_USAGE, new WorkerUsage(worker, workers));
        }
    }

    /**
     * Rail installed after an inner worker finishes, so its usage survives the last business
     * callback.
     *
     * @since 2026-10-23
     */
    public static final class AfterWorkerUsage extends AgentRail {
        /**
         * Registers the rail at the tail of the subsequent instance chain with the lowest priority.
         */
        public AfterWorkerUsage() {
            setPriority(Integer.MIN_VALUE);
        }

        @Override
        public void afterInvoke(AgentCallbackContext context) {
            Object worker = context.getExtra().remove(WORKER_USAGE);
            if (worker instanceof WorkerUsage usage) {
                try {
                    usage.usage().close();
                } finally {
                    usage.workers().leave();
                }
            }
        }
    }

    private record WorkerUsage(SkillInvocationGuard.InvocationUsage usage, WorkerTracker workers) {
    }

    private static final class WorkerTracker {
        private int active;

        synchronized int active() {
            return active;
        }
        synchronized void enter() {
            active++;
        }
        synchronized void leave() {
            active--;
            notifyAll();
        }

        void awaitChildren(int baseline) {
            synchronized (this) {
                while (active > baseline) {
                    try {
                        wait();
                    } catch (InterruptedException cancellation) {
                        // Cancellation remains a request; completion is still required.
                    }
                }
            }
        }
    }

    private static final class StreamAgent extends BaseAgent {
        private final Object actual;
        private final SkillInvocationGuard.InvocationUsage usage;
        private final WorkerProtection workerProtection;
        private final AtomicBoolean started = new AtomicBoolean();
        private final WorkerTracker workers;
        private final int workerBaseline;
        private final Runnable awaitDispatched;

        private StreamAgent(
                Object actual, SkillInvocationGuard.InvocationUsage usage, WorkerProtection workerProtection,
                WorkerTracker workers, int workerBaseline, Runnable awaitDispatched) {
            super(card(actual));
            this.actual = actual;
            this.usage = usage;
            this.workerProtection = workerProtection;
            this.workers = workers;
            this.workerBaseline = workerBaseline;
            this.awaitDispatched = awaitDispatched;
        }

        @Override
        public BaseAgent configure(Object configuration) {
            throw new UnsupportedOperationException("A protected stream borrows an already configured Agent");
        }

        @Override
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> modes) {
            started.set(true);
            Iterator<Object> raw;
            try {
                if (actual instanceof BaseAgent base) {
                    raw = base.stream(inputs, session, modes);
                } else if (actual instanceof DeepAgent deepAgent) {
                    // Erasure leaves no way to type-test the parameterised mapping at runtime, so
                    // the conversion below stays explicit and is suppressed locally.
                    @SuppressWarnings("unchecked")
                    Map<String, Object> mappedInputs = (Map<String, Object>) inputs;
                    raw = deepAgent.stream(mappedInputs, session, modes);
                } else {
                    throw new IllegalArgumentException("Protected skill streams require BaseAgent or DeepAgent");
                }
            } catch (RuntimeException | Error failure) {
                // Also protect a public task-loop runtime which dispatched before a setup error.
                awaitDispatched.run();
                workers.awaitChildren(workerBaseline);
                workerProtection.close();
                usage.close();
                throw failure;
            }
            return new CompletionIterator(
                    raw, actual, session.getSessionId(), usage, workerProtection, workers, workerBaseline,
                    awaitDispatched);
        }

        private void cancelBeforeStart() {
            if (!started.get()) {
                workerProtection.close();
                usage.close();
            }
        }

        private static AgentCard card(Object actual) {
            if (actual instanceof BaseAgent base) {
                return base.getCard();
            }
            if (actual instanceof DeepAgent deep) {
                return deep.getCard();
            }
            throw new IllegalArgumentException("Protected skill streams require BaseAgent or DeepAgent");
        }
    }

    /** The raw iterator is wrapped before Runner can attach its postRun/cancellation wrapper. */
    private static final class CompletionIterator implements OperatorStream<Object> {
        private final Iterator<Object> raw;
        private final Object actual;
        private final String sessionId;
        private final SkillInvocationGuard.InvocationUsage usage;
        private final WorkerProtection workerProtection;
        private boolean completed;
        private boolean cancellationRequested;
        private final WorkerTracker workers;
        private final int workerBaseline;
        private final Runnable awaitDispatched;

        private CompletionIterator(
                Iterator<Object> raw, Object actual, String sessionId, SkillInvocationGuard.InvocationUsage usage,
                WorkerProtection workerProtection, WorkerTracker workers, int workerBaseline,
                Runnable awaitDispatched) {
            this.raw = raw;
            this.actual = actual;
            this.sessionId = sessionId;
            this.usage = usage;
            this.workerProtection = workerProtection;
            this.workers = workers;
            this.workerBaseline = workerBaseline;
            this.awaitDispatched = awaitDispatched;
        }

        @Override
        public boolean hasNext() {
            if (completed) {
                return false;
            }
            boolean next = raw.hasNext();
            if (!next) {
                complete();
            }
            return next;
        }

        @Override
        public Object next() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            return raw.next();
        }

        @Override
        public void close() {
            if (completed) {
                return;
            }
            Thread.interrupted();
            try {
                requestCancellation();
                while (!completed) {
                    // Cancellation only requests interruption. Raw producer completion remains required.
                    Thread.interrupted();
                    try {
                        if (raw.hasNext()) {
                            raw.next();
                        } else {
                            complete();
                        }
                    } catch (BaseError intervalTimeout) {
                        if (!isStreamIntervalTimeout(intervalTimeout)) {
                            throw intervalTimeout;
                        }
                        // StreamWriterManager's idle timeout is not producer completion. Retry the raw
                        // iterator without letting Runner postRun create a synthetic terminal frame.
                    }
                }
            } catch (RuntimeException | Error failure) {
                // No actual completion evidence: keep the retained usage. Publication then fails its
                // bounded drain instead of replacing resources still accessible to the producer.
                LOG.error(
                        "Skill stream completion could not be confirmed; usage remains protected"
                        + " type={}", failure.getClass().getSimpleName());
                throw failure;
            }
        }

        private void requestCancellation() {
            if (cancellationRequested) {
                return;
            }
            cancellationRequested = true;
            if (actual instanceof DeepAgent deep) {
                deep.requestAbort(sessionId);
            }
            if (raw instanceof AutoCloseable closeable) {
                SkillHubCloseables.close(closeable).ifPresent(cancellationFailure -> LOG.warn(
                        "Skill producer cancellation failed type={}",
                        cancellationFailure.getClass().getSimpleName()));
            }
        }

        private void complete() {
            awaitDispatched.run();
            workers.awaitChildren(workerBaseline);
            completed = true;
            workerProtection.close();
            usage.close();
        }

        private static boolean isStreamIntervalTimeout(BaseError failure) {
            return failure.getCode() == StatusCode.STREAM_OUTPUT_FIRST_CHUNK_INTERVAL_TIMEOUT.getCode()
                    || failure.getCode() == StatusCode.STREAM_OUTPUT_CHUNK_INTERVAL_TIMEOUT.getCode();
        }
    }
}

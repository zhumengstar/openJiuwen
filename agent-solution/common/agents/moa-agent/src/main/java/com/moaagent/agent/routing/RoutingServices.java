/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.interaction.narration.NarrationStage;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.routing.cardinality.TaskCardinality;
import com.moaagent.agent.routing.context.RoutingAnalysisInput;
import com.moaagent.agent.support.Cancellations;
import com.moaagent.agent.support.LogFields;
import com.openjiuwen.core.session.AgentSessionApi;

import org.slf4j.MDC;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 框架为单次路由提供的分析服务，统一缓存结果、失败和超时；业务无需实现或注册。
 *
 * @since 0.1.0
 */
public final class RoutingServices implements AutoCloseable {
    private final RoutingAnalysisInput input;
    private final AgentSessionApi session;
    private final IntentRouter.Services components;
    private final ThreadPoolExecutor analysisExecutor;
    private final ThreadPoolExecutor arbitrationExecutor;
    private final Duration analysisTimeout;
    private final Duration arbitrationTimeout;
    private final ProgressNarrationCoordinator progress;
    private final List<CandidateCard> selectionCandidates;
    private final boolean scoped;
    private final Map<List<CandidateCard>, Pending<List<Integer>>> arbitrations = new LinkedHashMap<>();
    private Pending<List<CandidateCard>> recognition;
    private Pending<TaskCardinality> cardinality;
    private AnalysisSnapshot snapshot;
    private long deadline;

    RoutingServices(RoutingAnalysisInput input, AgentSessionApi session, IntentRouter.Services components,
            ThreadPoolExecutor analysisExecutor, ThreadPoolExecutor arbitrationExecutor,
            Duration analysisTimeout, Duration arbitrationTimeout, ProgressNarrationCoordinator progress,
            List<CandidateCard> recognized, List<CandidateCard> scope) {
        this.input = input;
        this.session = session;
        this.components = components;
        this.analysisExecutor = analysisExecutor;
        this.arbitrationExecutor = arbitrationExecutor;
        this.analysisTimeout = analysisTimeout;
        this.arbitrationTimeout = arbitrationTimeout;
        this.progress = progress;
        this.scoped = scope != null;
        this.selectionCandidates = scope == null ? List.of() : List.copyOf(scope);
        if (recognized != null) {
            this.recognition = new Pending<>(CompletableFuture.completedFuture(scope(recognized)), Long.MAX_VALUE);
        }
    }

    /**
     * 读取意图候选，首次读取时执行识别；交接候选始终受框架范围约束。
     *
     * @return 本轮只读候选快照
     */
    public List<CandidateCard> recognizedCandidates() {
        startRecognition();
        return recognition.await();
    }

    /**
     * 读取任务数，首次读取时执行判断。
     *
     * @return 本轮任务数判断
     */
    public TaskCardinality taskCardinality() {
        startCardinality();
        return cardinality.await();
    }

    /**
     * 并行启动尚未执行的识别与任务数判断，复用此前的结果和共同分析期限。
     *
     * @return 候选与任务数的只读分析快照
     */
    public AnalysisSnapshot analyze() {
        if (snapshot != null) {
            return snapshot;
        }
        var narration = progress.start(session, NarrationStage.ROUTING_ANALYSIS, Map.of());
        try {
            startRecognition();
            startCardinality();
            snapshot = new AnalysisSnapshot(recognition.await(), cardinality.await());
            return snapshot;
        } catch (Failure failure) {
            narration.finish(failure.reason());
            throw failure;
        } finally {
            narration.close();
        }
    }

    /**
     * 对指定候选快照仲裁，同一有序列表只调用一次，返回值由框架校验。
     *
     * @param candidates 本轮识别候选的有序子集
     * @return 原列表从 1 开始的序号；空列表表示未选中
     */
    public List<Integer> arbitrate(List<CandidateCard> candidates) {
        List<CandidateCard> allowed = List.copyOf(candidates);
        if (!recognizedCandidates().containsAll(allowed) || allowed.stream().distinct().count() != allowed.size()) {
            throw new IllegalArgumentException("仲裁候选必须是本轮识别候选的不重复子集");
        }
        Pending<List<Integer>> previous = arbitrations.get(allowed);
        if (previous != null) {
            return previous.await();
        }
        var narration = progress.start(session, NarrationStage.ROUTING_ARBITRATION, Map.of());
        try {
            var pending = new Pending<>(submit(arbitrationExecutor, () -> select(allowed)),
                    System.nanoTime() + arbitrationTimeout.toNanos());
            arbitrations.put(allowed, pending);
            return pending.await();
        } catch (Failure failure) {
            narration.finish(failure.reason());
            throw failure;
        } finally {
            narration.close();
        }
    }

    /**
     * 返回 SELECT 交接允许客户澄清的范围，普通请求为空。
     *
     * @return 框架约束的只读交接候选
     */
    public List<CandidateCard> selectionCandidates() {
        return selectionCandidates;
    }

    private void startRecognition() {
        if (recognition == null) {
            recognition = new Pending<>(submit(analysisExecutor,
                    () -> scope(components.recognition().recognize(input, session))), analysisDeadline());
        }
    }

    private void startCardinality() {
        if (cardinality == null) {
            cardinality = new Pending<>(submit(analysisExecutor,
                    () -> Objects.requireNonNull(components.cardinality().classify(input))), analysisDeadline());
        }
    }

    private long analysisDeadline() {
        if (deadline == 0) {
            deadline = System.nanoTime() + analysisTimeout.toNanos();
        }
        return deadline;
    }

    private List<CandidateCard> scope(List<CandidateCard> candidates) {
        List<CandidateCard> candidateSnapshot = List.copyOf(candidates);
        return scoped ? candidateSnapshot.stream().filter(selectionCandidates::contains).toList() : candidateSnapshot;
    }

    private List<Integer> select(List<CandidateCard> candidates) throws Exception {
        String previousSession = MDC.get("moaArbitrationSession");
        MDC.put("moaArbitrationSession", LogFields.session(session));
        try {
            List<Integer> selected = components.arbitration().select(input, candidates);
            if (selected == null || selected.stream().anyMatch(index -> index == null
                    || index < 1 || index > candidates.size())
                    || selected.stream().distinct().count() != selected.size()) {
                throw new IllegalArgumentException("仲裁编号列表非法");
            }
            return List.copyOf(selected);
        } finally {
            if (previousSession == null) {
                MDC.remove("moaArbitrationSession");
            } else {
                MDC.put("moaArbitrationSession", previousSession);
            }
        }
    }

    private static <T> Future<T> submit(ThreadPoolExecutor executor, Callable<T> action) {
        try {
            return executor.submit(action);
        } catch (RejectedExecutionException exception) {
            return CompletableFuture.failedFuture(exception);
        }
    }

    @Override
    public void close() {
        if (recognition != null) {
            recognition.future.cancel(true);
        }
        if (cardinality != null) {
            cardinality.future.cancel(true);
        }
        arbitrations.values().forEach(pending -> pending.future.cancel(true));
        analysisExecutor.purge();
        arbitrationExecutor.purge();
    }

    /**
     * 本轮识别与任务数分析的不可变结果。
     *
     * @param candidates 意图候选
     * @param cardinality 任务数
     */
    public record AnalysisSnapshot(List<CandidateCard> candidates, TaskCardinality cardinality) {
        public AnalysisSnapshot {
            candidates = List.copyOf(candidates);
            Objects.requireNonNull(cardinality);
        }
    }

    /**
     * 框架分析调用失败，区分请求中断和服务不可用。
     */
    public static final class Failure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final String reason;

        private Failure(String reason, Exception cause) {
            super(cause);
            this.reason = reason;
        }

        /**
         * 返回不含业务输入的失败原因。
         *
         * @return 框架失败标识
         */
        public String reason() {
            return reason;
        }
    }

    private static final class Pending<T extends Object> {
        private final Future<T> future;
        private final long deadline;
        private Failure failure;

        private Pending(Future<T> future, long deadline) {
            this.future = future;
            this.deadline = deadline;
        }

        private T await() {
            if (failure != null) {
                throw failure;
            }
            try {
                return future.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException exception) {
                future.cancel(true);
                throw Cancellations.propagate("MOA-ROUTING analysis interrupted", exception);
            } catch (ExecutionException | TimeoutException exception) {
                if (exception.getCause() instanceof CancellationException cancellation) {
                    future.cancel(true);
                    throw cancellation;
                }
                failure = new Failure("analysis_unavailable", exception);
            }
            future.cancel(true);
            throw failure;
        }
    }
}

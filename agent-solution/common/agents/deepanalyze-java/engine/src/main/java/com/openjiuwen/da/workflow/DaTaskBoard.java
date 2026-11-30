/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import com.openjiuwen.agents.orchestration.MemberActivity;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 委托任务板——delegate_task / task_output 两件工具的共享执行面（1030 §二.7）。
 *
 * <p>进程级单例（Spring Bean，close 由容器推断销毁）：submit 即异步、返回
 * task_id；statusOf 轮询读态。任务按提交时的 DA 会话分区（{@link DaOrchestrationScope}）：
 * 任务 id 在会话内单调生成（{@code task-<seq>}），查询与列表只看当前会话的任务，
 * 另一个会话拿同一个 id 查不到。completed/failed 终态不删除（查询面要求可回看；
 * 内存态，重启即清，与 Redis TaskStore 的持久语义分属两层）。任务可带执行体的活动记录（{@link MemberActivity}：
 * 收到的任务、工具调用与结果），状态查询附带其摘要，subagent_transcript 按任务 id 查全文。</p>
 *
 * @since 0.1.3
 */
public final class DaTaskBoard implements AutoCloseable {
    private final ExecutorService pool;
    private final Map<String, Map<String, CompletableFuture<String>>> tasksBySession = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> seqBySession = new ConcurrentHashMap<>();
    private final Map<String, Map<String, MemberActivity>> activitiesBySession = new ConcurrentHashMap<>();

    /**
     * 构造任务板。
     *
     * @param parallelism 最大并发
     */
    public DaTaskBoard(final int parallelism) {
        if (parallelism < 1) {
            throw new IllegalArgumentException("parallelism must be >= 1, got " + parallelism);
        }
        this.pool = new java.util.concurrent.ThreadPoolExecutor(parallelism, parallelism,
                0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>());
    }

    /**
     * 提交委托任务（异步），归属当前会话。
     *
     * @param execution 执行体（返回产物文本；抛异常即 FAILED）
     * @return 任务 id（会话内唯一）
     */
    public String submit(final java.util.function.Supplier<String> execution) {
        Objects.requireNonNull(execution, "execution");
        return submitTracked(taskId -> new Tracked(execution, null));
    }

    /**
     * 提交委托任务（异步）并登记执行体的活动记录，归属当前会话。
     *
     * @param plan 任务 id → 执行体与活动记录（在提交线程上调用）
     * @return 任务 id（会话内唯一）
     */
    public String submitTracked(final java.util.function.Function<String, Tracked> plan) {
        Objects.requireNonNull(plan, "plan");
        String owner = DaOrchestrationScope.currentKey();
        String taskId = "task-" + seqBySession.computeIfAbsent(owner, key -> new AtomicLong()).incrementAndGet();
        Tracked tracked = Objects.requireNonNull(plan.apply(taskId), "tracked");
        if (tracked.activity() != null) {
            activitiesBySession.computeIfAbsent(owner, key -> new ConcurrentHashMap<>())
                    .put(taskId, tracked.activity());
        }
        tasksBySession.computeIfAbsent(owner, key -> Collections.synchronizedMap(new LinkedHashMap<>()))
                .put(taskId, CompletableFuture.supplyAsync(tracked.execution(), pool));
        return taskId;
    }

    /**
     * 当前会话里某个任务的执行体活动记录。
     *
     * @param taskId 任务 id
     * @return 活动记录；未登记、未知 id 或属于其他会话时为空
     */
    public Optional<MemberActivity> activityOf(final String taskId) {
        Map<String, MemberActivity> activities = activitiesBySession.get(DaOrchestrationScope.currentKey());
        return Optional.ofNullable(activities == null || taskId == null ? null : activities.get(taskId));
    }

    /**
     * 查询当前会话里某个任务的状态与产物。
     *
     * @param taskId 任务 id
     * @return {status, output?}——completed 带 output；failed 带 error；未知 id 或属于其他会话时为空
     */
    public Optional<Map<String, Object>> statusOf(final String taskId) {
        CompletableFuture<String> future = currentTasks().get(taskId);
        if (future == null) {
            return Optional.empty();
        }
        Map<String, Object> status = new LinkedHashMap<>();
        if (!future.isDone()) {
            status.put("status", TaskStatus.RUNNING.name().toLowerCase(java.util.Locale.ROOT));
        } else {
            try {
                status.put("status", TaskStatus.COMPLETED.name().toLowerCase(java.util.Locale.ROOT));
                status.put("output", future.join() == null ? "" : future.join());
            } catch (java.util.concurrent.CompletionException ex) {
                status.clear();
                status.put("status", TaskStatus.FAILED.name().toLowerCase(java.util.Locale.ROOT));
                status.put("error", ex.getCause() == null ? String.valueOf(ex) : String.valueOf(ex.getCause()
                        .getMessage()));
            }
        }
        // 执行体在做什么（运行中也看得到：最近的工具、调用次数）
        activityOf(taskId).ifPresent(activity -> status.put("member", activity.summary()));
        return Optional.of(status);
    }

    /**
     * 列出当前会话的全部任务 id（workflow_status 的 list 面）。
     *
     * @return 任务 id 列表（提交序）
     */
    public List<String> listAll() {
        Map<String, CompletableFuture<String>> tasks = currentTasks();
        synchronized (tasks) {
            return List.copyOf(tasks.keySet());
        }
    }

    private Map<String, CompletableFuture<String>> currentTasks() {
        return tasksBySession.getOrDefault(DaOrchestrationScope.currentKey(), Collections.synchronizedMap(Map.of()));
    }

    @Override
    public void close() {
        pool.shutdown();
    }

    /**
     * 一个委托任务的执行体与活动记录。
     *
     * @param execution 执行体（返回产物文本；抛异常即 FAILED）
     * @param activity 执行体的活动记录（null：不登记）
     */
    public record Tracked(java.util.function.Supplier<String> execution, MemberActivity activity) {
    }
}

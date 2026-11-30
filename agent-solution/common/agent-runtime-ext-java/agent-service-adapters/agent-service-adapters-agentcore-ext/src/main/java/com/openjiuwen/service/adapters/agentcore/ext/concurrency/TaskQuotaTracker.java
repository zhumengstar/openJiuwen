/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.concurrency;

import com.openjiuwen.service.spec.concurrency.ActiveTaskQuery;
import com.openjiuwen.service.spec.concurrency.ActiveTaskInfo;
import com.openjiuwen.service.spec.concurrency.ConcurrencyLoadSnapshot;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionListener;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks active task information for quota lifecycle management (DFX-002).
 *
 * <p>Implements {@link TaskAdmissionListener} to record a task at admission
 * and forget it at release. Under the consequence-landed release model
 * (DFX-006) the admission-release coordinator owns a permit from admission
 * until the round's terminal or interrupted event has been consumed by the
 * main event processor, so a task stays visible from {@code snapshot()} for
 * approximately as long as it occupies admission quota: the whole
 * orchestrated processing — including agent construction and any orchestrator
 * re-drive — plus the downstream consequence delivery, bounded by the TTL
 * fallback when consequences are lost.
 *
 * <p><strong>Count source.</strong> {@code snapshot()}'s
 * {@code currentActiveTasks} reads {@link TaskAdmissionGate#currentCount()}
 * directly, so it always equals the authoritative quota occupancy — the same
 * value 503 admission decisions use. The per-task {@code tasks} list is fed
 * by {@code onAdmitted}/{@code onReleased} notifications:
 * {@code onAdmitted} fires in the executor's admission scope,
 * {@code onReleased} on the coordinator's release path (event-processor or
 * TTL-scheduler thread); neither is atomic with {@code tryAcquire} and
 * {@code release}, so during those sub-millisecond windows the list size may
 * lag the count by one. Consumers needing the exact quota occupancy must use
 * {@code currentActiveTasks}; the list is task metadata (which tasks, since
 * when), not a counting primitive.
 *
 * <p>Entries are keyed by taskId (falling back to the conversationId when a
 * transport provides no task id), so concurrent tasks from the same
 * conversation are tracked independently instead of overwriting each other.
 * The quota count itself (tryAcquire/release) is managed by the
 * {@link TaskAdmissionGate}; this class only records task metadata.
 *
 * @since 0.1.0
 */
public class TaskQuotaTracker implements ActiveTaskQuery, TaskAdmissionListener {
    private final ConcurrentHashMap<String, ActiveTaskInfo> activeTasks = new ConcurrentHashMap<>();

    private final TaskAdmissionGate admissionGate;

    /**
     * Creates a tracker linked to the given admission gate for snapshot max.
     *
     * <p>Accepts any {@link TaskAdmissionGate} implementation (default or
     * user-defined) so the tracker keeps working when the default
     * {@code TaskAdmissionControl} is backed off by a custom gate bean.
     *
     * @param admissionGate the admission gate providing the concurrency limit
     */
    public TaskQuotaTracker(TaskAdmissionGate admissionGate) {
        this.admissionGate = admissionGate;
    }

    @Override
    public void onAdmitted(String taskId, String conversationId) {
        ActiveTaskInfo info = new ActiveTaskInfo(taskId, conversationId, "WORKING",
                Instant.now().toString());
        activeTasks.put(key(taskId, conversationId), info);
    }

    @Override
    public void onReleased(String taskId, String conversationId) {
        activeTasks.remove(key(taskId, conversationId));
    }

    @Override
    public ConcurrencyLoadSnapshot snapshot() {
        List<ActiveTaskInfo> tasks = new ArrayList<>(activeTasks.values());
        return new ConcurrencyLoadSnapshot(
                admissionGate != null ? admissionGate.limit() : -1,
                admissionGate != null ? admissionGate.currentCount() : tasks.size(),
                tasks);
    }

    private static String key(String taskId, String conversationId) {
        return taskId != null ? taskId : "conversation:" + conversationId;
    }
}

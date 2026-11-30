/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * compat 任务注册表：taskId 到运行态记录的进程内映射。
 *
 * <p>支撑 DA 形态控制面端点：取消（协作式标志）、状态查询、按会话任务列表、
 * 中断回答的待答标记。与事件缓冲同生命周期：完成任务的记录按 completedTtlMs
 * 惰性逐出（随新注册触发清扫，不另起线程）。进程重启后记录不恢复
 * （任务快照持久化归共享 PG/FEAT-003 面，本表只承载在进程内运行过的任务）。</p>
 *
 * @since 0.1.1
 */
public class DaTaskRegistry {
    private final Map<String, DaTaskRecord> records = new ConcurrentHashMap<>();
    private final long completedTtlMs;

    /**
     * 构造注册表。
     *
     * @param completedTtlMs 已完成记录保留时长（毫秒，与事件缓冲同口径）
     */
    public DaTaskRegistry(long completedTtlMs) {
        this.completedTtlMs = completedTtlMs;
    }

    /**
     * 注册新任务（running 态），并惰性清扫超期的已完成记录。
     *
     * @param record 任务记录
     */
    public void register(DaTaskRecord record) {
        sweepCompleted();
        records.put(record.getTaskId(), record);
    }

    /**
     * 按 taskId 查询。
     *
     * @param taskId 任务 id
     * @return 记录（不存在时为空）
     */
    public Optional<DaTaskRecord> get(String taskId) {
        return Optional.ofNullable(records.get(taskId));
    }

    /**
     * 按会话列出任务（创建时刻升序）。
     *
     * @param sessionId 会话 id
     * @return 任务记录列表
     */
    public List<DaTaskRecord> listBySession(String sessionId) {
        return records.values().stream().filter(record -> record.getSessionId().equals(sessionId))
                .sorted((left, right) -> Long.compare(left.getCreatedAt(), right.getCreatedAt())).toList();
    }

    /**
     * 请求取消：仅运行中（含待回答）任务可取消（DA 同源：不存在或非运行中即 404）。
     * 待回答任务的 run 已在 core 侧收尾，取消由调用方直接落定终态；
     * 执行中任务的取消由执行桥在下一 chunk 处协作式落定。
     *
     * @param taskId 任务 id
     * @return 取消受理返回 true
     */
    public boolean requestCancel(String taskId) {
        DaTaskRecord record = records.get(taskId);
        if (record == null || !"running".equals(record.getStatus())) {
            return false;
        }
        record.requestCancel();
        return true;
    }

    private void sweepCompleted() {
        long now = System.currentTimeMillis();
        records.values().removeIf(record -> record.getCompletedAt() > 0L
                && now - record.getCompletedAt() > completedTtlMs);
    }
}

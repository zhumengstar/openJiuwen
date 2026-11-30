/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.ownstore;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import javax.sql.DataSource;

/**
 * workflows 仓储（FEAT-069 §3.2/§4.4）——执行记录两笔写（started/终态）
 * 与保留期自洁。
 *
 * <p>a2a_task_id 为本特性加列（推论 1：与上游 agent_tasks 按 A2A taskId
 * 关联）；既有行该列为空属正常。</p>
 *
 * @since 0.1.4
 */
public class DaWorkflowRepo {
    /** 批删分块上限（防超 PG 参数上限 ≈32k）。 */
    private static final int DELETE_CHUNK = 500;

    private final JdbcTemplate jdbc;

    /**
     * 构造仓储。
     *
     * @param dataSource agent 账号读写数据源
     */
    public DaWorkflowRepo(final DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    /**
     * 任务开始行（status='running'；行 id 由调用侧固化传入——重试幂等）。
     *
     * <p>goal/agent_count 为前端卡片渲染字段（Remote 缺口定案的字段完整性
     * 对账补齐——TS 读面直读共享库后这两列必须有值）。</p>
     *
     * @param row 起任务写入行（参数对象）
     */
    public void insertStarted(final DaWorkflowStart row) {
        // taskId 双落 a2a_task_id（L2 §5.1 新列）与 TS 既有 parent_task_id
        // （028 索引列——TS 读面 mapRow 消费）——同一事实双列承载过渡态，
        // TS 退役后 a2a_task_id 收敛单列
        jdbc.update("INSERT INTO workflows (id, session_id, a2a_task_id, parent_task_id, "
                        + "team_name, mode, goal, agent_count, status, started_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'running', now()) "
                        + "ON CONFLICT (id) DO NOTHING",
                row.workflowId(), row.sessionId(), row.a2aTaskId(), row.a2aTaskId(),
                row.teamName(), row.mode(), row.goal(), row.agentCount());
    }

    /**
     * 任务终态（status/result/error；completed_at 落 now）。
     *
     * @param workflowId 行 id
     * @param status 终态（completed/failed/cancelled——TS 词表）
     * @param resultJson 结果 JSON（可空；JSONB 列经 CAST）
     * @param error 错误文本（可空）
     */
    public void updateTerminal(final String workflowId, final String status,
            final String resultJson, final String error) {
        jdbc.update("UPDATE workflows SET status = ?, "
                + "result = CAST(? AS jsonb), error = ?, completed_at = now() WHERE id = ?",
                status, resultJson, error, workflowId);
    }

    /**
     * 删除早于截止的终态行（连同 workflow_logs；自洁用）。
     *
     * <p>日志先删、行后删——中断残留（日志已删行仍在）由下轮自洁收敛
     * （行仍为终态且超期，重删为 no-op）。</p>
     *
     * @param cutoff 截止时刻
     * @return 删除的 workflows 行数
     */
    public int deleteTerminalOlderThan(final Instant cutoff) {
        List<String> ids = jdbc.queryForList(
                "SELECT id FROM workflows WHERE status IN ('completed', 'failed', 'cancelled') "
                        + "AND completed_at < ?", String.class, Timestamp.from(cutoff));
        int total = 0;
        for (int start = 0; start < ids.size(); start += DELETE_CHUNK) {
            List<String> chunk = ids.subList(start, Math.min(start + DELETE_CHUNK, ids.size()));
            String placeholders = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            Object[] args = chunk.toArray();
            jdbc.update("DELETE FROM workflow_logs WHERE workflow_id IN (" + placeholders + ")", args);
            jdbc.update("DELETE FROM workflows WHERE id IN (" + placeholders + ")", args);
            total += chunk.size();
        }
        return total;
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.ownstore;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

import javax.sql.DataSource;

/**
 * workflow_logs 仓储（FEAT-069 §3.2/§4.4）——事件行批量写与按
 * workflow 级联删（自洁用）。
 *
 * <p>content 为 JSONB 列（CAST 写入；NUL 字节/孤立代理对须在上游 mapper
 * 消毒——TS 仓 session-memory.ts:10 的 PG 限制实证适用于全部 PG 文本与
 * JSON 载体）。</p>
 *
 * @since 0.1.4
 */
public class DaWorkflowLogRepo {
    private static final String INSERT_SQL = "INSERT INTO workflow_logs (id, workflow_id, "
            + "agent_id, role, turn, event_type, tool_name, content, duration_ms, model_id, "
            + "tokens_in, tokens_out) VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, ?) "
            + "ON CONFLICT (id) DO NOTHING";

    private final JdbcTemplate jdbc;

    /**
     * 构造仓储。
     *
     * @param dataSource agent 账号读写数据源
     */
    public DaWorkflowLogRepo(final DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    /**
     * 事件行批量写（writer 线程批量 flush 的落点）。
     *
     * @param rows 事件行（created_at 落 DB now()）
     */
    public void batchInsert(final List<DaWorkflowLogRow> rows) {
        jdbc.batchUpdate(INSERT_SQL, rows, rows.size(), this::bindRow);
    }

    /**
     * 读 workflow 既有最大 turn（drop_marker 补记的 turn 续接面——L2 §3.2
     * 「turn＝该 workflow 既有最大 turn+1」）。
     *
     * @param workflowId workflow id
     * @return 最大 turn（无行为空）
     */
    public java.util.Optional<Integer> findMaxTurn(final String workflowId) {
        List<Integer> rows = jdbc.query(
                "SELECT MAX(turn) FROM workflow_logs WHERE workflow_id = ?",
                (rs, rowNum) -> rs.getObject(1, Integer.class), workflowId);
        return rows.isEmpty() ? java.util.Optional.empty()
                : java.util.Optional.ofNullable(rows.get(0));
    }

    private void bindRow(final PreparedStatement ps, final DaWorkflowLogRow row) throws SQLException {
        ps.setString(1, row.id());
        ps.setString(2, row.workflowId());
        ps.setString(3, row.agentId());
        ps.setString(4, row.role());
        setObject(ps, 5, row.turn());
        ps.setString(6, row.eventType());
        ps.setString(7, row.toolName());
        ps.setString(8, row.contentJson());
        setObject(ps, 9, row.durationMs());
        ps.setString(10, row.modelId());
        setObject(ps, 11, row.tokensIn());
        setObject(ps, 12, row.tokensOut());
    }

    private static void setObject(final PreparedStatement ps, final int index, final Integer value)
            throws SQLException {
        if (value == null) {
            ps.setNull(index, java.sql.Types.INTEGER);
        } else {
            ps.setInt(index, value);
        }
    }
}

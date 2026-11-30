/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.ownstore;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

/**
 * reports/report_references 仓储（FEAT-069 §3.4/§4.4）——报告产出落库
 * （push 通道成功后）与保留期自洁。
 *
 * <p>report_references 对 reports 的库内 FK CASCADE 保留（自有表之间，
 * 推论 5 只拆对上游表的 FK）——删 reports 行即级联删引用，无需两步。
 * tenant_id 列按 TS 039 迁移在场，落键错误会导致 DA 侧 RLS 查询不可见
 * （需求文档 §3.8）。</p>
 *
 * @since 0.1.4
 */
public class DaReportRepo {
    private final JdbcTemplate jdbc;

    private final TransactionTemplate tx;

    /**
     * 构造仓储。
     *
     * @param dataSource agent 账号读写数据源
     */
    public DaReportRepo(final DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.tx = new TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
    }

    /**
     * 报告引用条目（level 词表 L0/L1/L2——TS 004 CHECK 约束）。
     *
     * @param refIndex 序号
     * @param docId 文档 id
     * @param pageId 页 id
     * @param title 标题
     * @param level 层级（L0/L1/L2）
     * @param snippet 摘录
     * @param highlight 高亮
     */
    public record ReportReferenceRecord(int refIndex, String docId, String pageId, String title,
            String level, String snippet, String highlight) {
    }

    /**
     * 报告行（id 可空——插入时生成）。
     *
     * @param id 行 id
     * @param sessionId 会话 id
     * @param messageId 关联消息/工具调用 id（TS 列 NOT NULL——push 面以推送
     *                  产物标识落）
     * @param title 标题
     * @param cleanContent 清洁正文
     * @param rawContent 原始正文
     * @param entitiesJson 实体 JSON 文本（可空）
     * @param tenantId 租户落键（缺省 default-user）
     */
    public record ReportRecord(String id, String sessionId, String messageId, String title,
            String cleanContent, String rawContent, String entitiesJson, String tenantId) {
    }

    /**
     * 报告行＋引用条目落库。
     *
     * @param report 报告行
     * @param references 引用条目（可空——无引用仅落报告行）
     */
    public void insertWithReferences(ReportRecord report,
            List<ReportReferenceRecord> references) {
        String reportId = report.id() != null ? report.id() : UUID.randomUUID().toString();
        tx.executeWithoutResult(status -> insertInTx(reportId, report, references));
    }

    private void insertInTx(String reportId, ReportRecord report,
            List<ReportReferenceRecord> references) {
        jdbc.update("INSERT INTO reports (id, session_id, message_id, title, clean_content, "
                        + "raw_content, entities, tenant_id) VALUES (?, ?, ?, ?, ?, ?, "
                        + "CAST(? AS jsonb), ?)",
                reportId, report.sessionId(), report.messageId(), report.title(),
                report.cleanContent(), report.rawContent(), report.entitiesJson(),
                report.tenantId());
        if (references == null || references.isEmpty()) {
            return;
        }
        jdbc.batchUpdate("INSERT INTO report_references (report_id, ref_index, doc_id, page_id, "
                        + "title, level, snippet, highlight) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                references, references.size(), (ps, ref) -> bindReference(ps, reportId, ref));
    }

    private void bindReference(final PreparedStatement ps, final String reportId,
            final ReportReferenceRecord ref) throws SQLException {
        ps.setString(1, reportId);
        ps.setInt(2, ref.refIndex());
        ps.setString(3, ref.docId());
        ps.setString(4, ref.pageId());
        ps.setString(5, ref.title());
        ps.setString(6, ref.level());
        ps.setString(7, ref.snippet());
        ps.setString(8, ref.highlight());
    }

    /**
     * 删除创建时间早于截止的报告（引用经 FK CASCADE 级联删）。
     *
     * @param cutoff 截止时刻
     * @return 删除报告行数
     */
    public int deleteOlderThan(final Instant cutoff) {
        return jdbc.update("DELETE FROM reports WHERE created_at < ?", Timestamp.from(cutoff));
    }
}

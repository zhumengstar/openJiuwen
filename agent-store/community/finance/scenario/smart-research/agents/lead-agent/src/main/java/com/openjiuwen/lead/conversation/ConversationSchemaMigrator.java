/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.conversation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

/**
 * conversation 表启动迁移（批2 会话级参数方案 §三/§七 + 公司库·会话级隔离 2026-10）：
 * params / selected_kb 列兜底——information_schema 检测缺失则 ALTER TABLE ADD COLUMN
 * （存量库零手工 SQL；新库 ddl-auto:update 也会补——本迁移器是双保险，
 * 仿 ModelConfigSchemaMigrator 的保险丝模式，幂等）。
 *
 * @since v1.0.0
 */
@Component
public class ConversationSchemaMigrator {
    private static final Logger log = LoggerFactory.getLogger(ConversationSchemaMigrator.class);

    private final JdbcTemplate jdbc;

    public ConversationSchemaMigrator(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void migrate() {
        ensureParamsColumn();
        ensureSelectedKbColumn();
        ensureReportSubjectColumn();
    }

    /**
     * report_subject 列兜底（2026-10-10 报告名）：start_report 受理时模型自拟的 topic，
     *  中栏报告名取它（会话标题是用户原话）。VARCHAR(512)，老数据 NULL。 
     */
    private void ensureReportSubjectColumn() {
        ensureColumn("report_subject", "report_subject VARCHAR(512)");
    }

    /**
     * params 列兜底：information_schema 检测 → 缺失则 ALTER。 
     */
    private void ensureParamsColumn() {
        ensureColumn("params", "params TEXT");
    }

    /**
     * selected_kb 列兜底（统一知识库多选 2026-10-09）：KB 路由名 JSON 数组串，VARCHAR(1024)。
     *  存量 256（单选时期）→ ALTER MODIFY 加宽（多库数组可能超 256）。 
     */
    private void ensureSelectedKbColumn() {
        ensureColumn("selected_kb", "selected_kb VARCHAR(1024)");
        widenSelectedKbIfNeeded();
    }

    /**
     * 列宽加宽（ensureColumn 只 ADD 不改宽）：CHARACTER_MAXIMUM_LENGTH < 1024 → ALTER MODIFY。 
     */
    private void widenSelectedKbIfNeeded() {
        try {
            Integer len = jdbc.queryForObject(
                "SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'conversation' AND COLUMN_NAME = 'selected_kb'",
                Integer.class);
            if (len != null && len < 1024) {
                jdbc.execute("ALTER TABLE conversation MODIFY COLUMN selected_kb VARCHAR(1024)");
                log.info("ConversationSchemaMigrator: selected_kb column width {} -> 1024 (multi-select JSON array)",
                    len);
            }
        } catch (DataAccessException e) {
            log.warn("ConversationSchemaMigrator: selected_kb column width detect/widen failed (does not block "
                    + "startup): {}", e.getMessage());
        }
    }

    /**
     * 通用列兜底：information_schema 检测 → 缺失则 ALTER ADD COLUMN。 
     *
     * @param column 列。
     * @param ddl 参数 ddl。
     */
    private void ensureColumn(String column, String ddl) {
        try {
            Integer cnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'conversation' AND COLUMN_NAME = '" + column + "'",
                Integer.class);
            if (cnt == null || cnt == 0) {
                jdbc.execute("ALTER TABLE conversation ADD COLUMN " + ddl);
                log.info("ConversationSchemaMigrator: conversation.{} column added", column);
            }
        } catch (DataAccessException e) {
            log.warn("ConversationSchemaMigrator: {} column detect/add failed (does not block startup): {}",
                column, e.getMessage());
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.ownstore;

import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import javax.sql.DataSource;

/**
 * agent 属主面 schema 初始化器（FEAT-069 §4.3）——启动期幂等执行
 * {@code db/agent-schema.sql}（建表/加列/拆 FK 全 IF [NOT] EXISTS），随后
 * 校验两处 FK 确不存在，最后收口僵尸 running 行。
 *
 * <p>FK 校验动机：约束名漂移时 DROP IF EXISTS 会静默 no-op 致 FK 残留
 * ——残留即启动失败并指明实际约束名（防库内 CASCADE 与推论 5 显式删除
 * 前提相悖）。僵尸收口（裁决方案 A）：无终态的 running 行收口为词表内
 * failed＋error 标注「writer interrupted at restart」——下游零新词表值，
 * 与真实失败可区分。</p>
 *
 * <p>执行权限前提（部署面，GRANT 脚本头部登记）：agent 属主表 ownership
 * 移交与 schema CREATE 授权；前置未就绪时以 42501 失败、fail-fast 启动
 * 失败，权限缺失不静默跳过。</p>
 *
 * @since 0.1.4
 */
public class DaAgentSchemaInitializer {
    /** session_memory 对 sessions 的 FK 约束名（DA 001 迁移 PG 自动命名）。 */
    static final String SESSION_MEMORY_FK = "session_memory_session_id_fkey";

    /** reports 对 sessions 的 FK 约束名（DA 026 迁移显式命名）。 */
    static final String REPORTS_FK = "reports_session_id_fkey";

    /** 僵尸行收口的 error 标注（词表内 failed＋可区分的成因文本）。 */
    static final String INTERRUPTED_ERROR = "writer interrupted at restart";

    private final JdbcTemplate jdbc;

    private final TransactionTemplate ddlTx;

    /**
     * 构造初始化器。
     *
     * @param dataSource agent 账号读写数据源
     */
    public DaAgentSchemaInitializer(final DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.ddlTx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    /**
     * 启动期执行：DDL 幂等演进 → FK 残留校验 → 僵尸行收口。
     *
     * @throws IllegalStateException DDL 执行失败或 FK 残留（fail-fast）
     */
    public void initialize() {
        executeScript();
        verifyForeignKeysDropped();
        sweepZombieRunning();
    }

    private void executeScript() {
        String script = readScript();
        // DDL 在无语句超时的事务内执行：连接级 statement_timeout（query-timeout-ms
        // 单点覆盖的会话 GUC）会把锁等待计入超时——CREATE INDEX（workflows 可大）
        // 与 ALTER TABLE 的 ACCESS EXCLUSIVE 等待在共享 PG 有活流量时现实可超
        // 默认 5s，fail-fast 启动即误杀；SET LOCAL 提交即还原，不污染池化连接
        ddlTx.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT set_config('statement_timeout', '0', true)", String.class);
            for (String statement : splitStatements(script)) {
                try {
                    jdbc.execute(statement);
                } catch (org.springframework.dao.DataAccessException ex) {
                    throw new IllegalStateException("agent-schema.sql statement failed: "
                            + firstLine(statement) + " -- " + ex.getMessage(), ex);
                }
            }
        });
    }

    private String readScript() {
        try {
            return new ClassPathResource("db/agent-schema.sql")
                    .getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("agent-schema.sql not readable", ex);
        }
    }

    /**
     * 按分号拆句并剔除注释行（脚本语句内不含分号；注释随首语句执行无害，
     * 纯注释尾块剔除防空语句）。
     *
     * @param script 脚本文本
     * @return 待执行语句列表
     */
    static List<String> splitStatements(final String script) {
        StringBuilder effective = new StringBuilder();
        for (String line : script.split("\n")) {
            if (line.strip().startsWith("--")) {
                continue;
            }
            effective.append(line).append('\n');
        }
        return Arrays.stream(effective.toString().split(";"))
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private void verifyForeignKeysDropped() {
        // 按表关系查（非按约束名——约束名漂移正是本校验要抓的场景）
        List<String> residual = jdbc.queryForList(
                "SELECT tc.constraint_name FROM information_schema.table_constraints tc "
                        + "JOIN information_schema.key_column_usage kcu "
                        + "ON tc.constraint_name = kcu.constraint_name "
                        + "AND tc.table_schema = kcu.table_schema "
                        + "JOIN information_schema.constraint_column_usage ccu "
                        + "ON tc.constraint_name = ccu.constraint_name AND tc.table_schema = ccu.table_schema "
                        + "WHERE tc.constraint_type = 'FOREIGN KEY' AND tc.table_schema = current_schema() "
                        + "AND tc.table_name IN ('session_memory', 'reports') "
                        + "AND ccu.table_name = 'sessions'",
                String.class);
        if (!residual.isEmpty()) {
            throw new IllegalStateException("FK to sessions residual after schema init "
                    + "(constraint name drifted — DROP IF EXISTS was a no-op): " + residual
                    + "；请人工核对该约束并按 agent-schema.sql 意图拆除");
        }
    }

    private void sweepZombieRunning() {
        int swept = jdbc.update(
                "UPDATE workflows SET status = 'failed', error = ?, completed_at = now() "
                        + "WHERE status = 'running'",
                INTERRUPTED_ERROR);
        if (swept > 0) {
            LoggerFactory.getLogger(DaAgentSchemaInitializer.class)
                    .info("zombie running workflows swept to failed: count={}", swept);
        }
    }

    private static String firstLine(final String statement) {
        return statement.split("\n", 2)[0].strip();
    }
}

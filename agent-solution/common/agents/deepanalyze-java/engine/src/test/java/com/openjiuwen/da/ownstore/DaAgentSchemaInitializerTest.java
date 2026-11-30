/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.ownstore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;

/**
 * DaAgentSchemaInitializer 单测（L2 §7.4 可承载面）：脚本拆句纯函数
 * （注释剔除/分号拆句/空句过滤）与语句失败 fail-fast（错误指明失败语句）。
 * DDL 幂等、FK 残留校验、僵尸行收口依赖 PG 方言（TIMESTAMPTZ/
 * ON CONFLICT）——H2 2.2 实测不承载，归 DaGrantScriptIntegrationTest 同
 * 环境的 PG 集成面。
 *
 * @since 0.1.4
 */
public class DaAgentSchemaInitializerTest {
    /**
     * 拆句：注释行剔除、分号拆句、首尾空白收口、纯注释尾块防空语句。
     */
    @Test
    void splitStatements_stripsCommentsAndSplits() {
        List<String> statements = DaAgentSchemaInitializer.splitStatements(
                "-- 头注释\nCREATE TABLE a (k TEXT);\n-- 中注释\nALTER TABLE a ADD COLUMN b TEXT;\n"
                        + "CREATE INDEX i ON a(b);\n-- 尾注释\n");
        assertThat(statements).containsExactly(
                "CREATE TABLE a (k TEXT)",
                "ALTER TABLE a ADD COLUMN b TEXT",
                "CREATE INDEX i ON a(b)");
    }

    /**
     * fail-fast 契约：语句执行失败抛 IllegalStateException 并指明失败语句
     * 首行（H2 对 PG 方言 TIMESTAMPTZ 的拒绝即天然故障注入）。
     */
    @Test
    void statementFailure_failsFastWithStatementName() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.h2.Driver");
        dataSource.setUrl("jdbc:h2:mem:daschemafail;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"
                + ";DATABASE_TO_LOWER=TRUE");
        assertThatThrownBy(() -> new DaAgentSchemaInitializer(dataSource).initialize())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("agent-schema.sql statement failed")
                .hasMessageContaining("CREATE TABLE IF NOT EXISTS agent_todos");
    }
}

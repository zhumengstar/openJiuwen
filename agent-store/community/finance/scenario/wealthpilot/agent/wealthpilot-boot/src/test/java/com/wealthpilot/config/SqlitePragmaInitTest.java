/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.config;

import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SQLite 连接级 PRAGMA 治理实证（application.yml 的 hikari data-source-properties 依据）。
 *
 * 结论一（回归文档）：sqlite-jdbc 的 Statement.execute 对分号分隔的多语句串只执行第一条，
 * 原计划的 connection-init-sql "PRAGMA a; PRAGMA b; PRAGMA c;" 中 b/c 会被静默丢弃。
 * 结论二（采用的机制）：连接 Properties（Hikari data-source-properties 即透传到此）中的
 * journal_mode / busy_timeout / synchronous 由 SQLiteConfig 在每条连接创建时逐个应用，全部生效。
 *
 * 临时目录建库，无外部依赖。WAL 是库级持久设置；busy_timeout / synchronous 是连接级。
 */
class SqlitePragmaInitTest {
    /**
     * 与原计划 connection-init-sql 相同的多语句串（用于实证其局限）
     */
    private static final String MULTI_STATEMENT_INIT_SQL =
            "PRAGMA journal_mode=WAL; PRAGMA busy_timeout=5000; PRAGMA synchronous=NORMAL;";

    private static int queryInt(Statement statement, String pragma) throws Exception {
        try (ResultSet rs = statement.executeQuery(pragma)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    private static String queryString(Statement statement, String pragma) throws Exception {
        try (ResultSet rs = statement.executeQuery(pragma)) {
            assertTrue(rs.next());
            return rs.getString(1).toLowerCase(Locale.ROOT);
        }
    }

    @Test
    void multiStatementInitSqlOnlyExecutesFirstStatement(@TempDir Path tempDir) throws Exception {
        Class.forName("org.sqlite.JDBC");
        Path dbFile = tempDir.resolve("multi-statement.db");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
             Statement statement = connection.createStatement()) {
            assertDoesNotThrow(() -> statement.execute(MULTI_STATEMENT_INIT_SQL));

            // 第一条生效：WAL 已开启
            assertEquals("wal", queryString(statement, "PRAGMA journal_mode"));

            // 第二条未生效：busy_timeout 仍是 sqlite-jdbc 驱动默认 3000，而非串里的 5000
            assertNotEquals(5000, queryInt(statement, "PRAGMA busy_timeout"),
                    "实证：sqlite-jdbc 多语句 execute 只执行第一条，connection-init-sql 方案不可行");
        }
    }

    @Test
    void driverConnectionPropertiesApplyAllPragmas(@TempDir Path tempDir) throws Exception {
        Class.forName("org.sqlite.JDBC");
        Path dbFile = tempDir.resolve("props-pragmas.db");

        // Hikari data-source-properties 最终以 Properties 透传给 driver.connect(url, props)
        Properties props = new Properties();
        props.setProperty("journal_mode", "WAL");
        props.setProperty("busy_timeout", "5000");
        props.setProperty("synchronous", "NORMAL");

        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath(), props);
             Statement statement = connection.createStatement()) {
            assertEquals("wal", queryString(statement, "PRAGMA journal_mode"));
            assertEquals(5000, queryInt(statement, "PRAGMA busy_timeout"));
            assertEquals(1, queryInt(statement, "PRAGMA synchronous"), "synchronous=NORMAL 对应值 1");
        }
    }
}

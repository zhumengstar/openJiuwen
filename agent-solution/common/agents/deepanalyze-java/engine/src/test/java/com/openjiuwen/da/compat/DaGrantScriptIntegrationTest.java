/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Optional;

/**
 * PG 集成面：①三账号越权矩阵抽样（agent 属主表可写、两向越权 42501；
 * 全矩阵逐表抽样由部署清单承载，此处为三点探针）；②PG 方言承载三面
 * （schema 初始化器幂等/僵尸收口/FK 拆除、KV upsert 语义、skill_usage
 * 按列分写——H2 不承载的方言面在此兑现）。
 * 需真实 PG＋已执行 db/grant-three-accounts.sql，经环境变量注入账号连接
 * （缺任一显式 SKIP——静默空批防线：skip 计数在测试输出可见）。
 *
 * <p>Env：DA_PG_TEST_AGENT_URL/USER/PASSWORD（agent 账号）、
 * DA_PG_TEST_DA_URL/USER/PASSWORD（作战部账号）。与真模型 E2E 的
 * DA_PG_JDBC_URL/USER/PASSWORD（application.yml 同名消费面）为两套独立
 * 契约——指向同一共享 PG 时须操作者自行保证一致（本类做 schema 变更、
 * E2E 做初始化器演进与记录面，指向不同库时两组各自绿但接线分叉）。</p>
 *
 * @since 0.1.4
 */
public class DaGrantScriptIntegrationTest {
    private static final String AGENT_URL = System.getenv("DA_PG_TEST_AGENT_URL");
    private static final String AGENT_USER = System.getenv("DA_PG_TEST_AGENT_USER");
    private static final String AGENT_PASSWORD = System.getenv("DA_PG_TEST_AGENT_PASSWORD");
    private static final String DA_URL = System.getenv("DA_PG_TEST_DA_URL");
    private static final String DA_USER = System.getenv("DA_PG_TEST_DA_USER");
    private static final String DA_PASSWORD = System.getenv("DA_PG_TEST_DA_PASSWORD");

    /**
     * agent 账号对属主表（workflows）可写：INSERT 成功（矩阵允许面抽样）。
     */
    @Test
    void agentAccount_writesOwnedTable() {
        Assumptions.assumeTrue(AGENT_URL != null && AGENT_USER != null && AGENT_PASSWORD != null,
                "PG 集成环境未注入（DA_PG_TEST_AGENT_*）——部署面承载，显式 SKIP");
        JdbcTemplate agent = jdbc(AGENT_URL, AGENT_USER, AGENT_PASSWORD);
        String id = "grant-it-" + System.nanoTime();
        try {
            agent.update("INSERT INTO workflows (id, session_id, status, started_at) "
                    + "VALUES (?, 'grant-it', 'completed', now())", id);
            assertThat(agent.queryForObject(
                    "SELECT COUNT(*) FROM workflows WHERE id = ?", Integer.class, id)).isEqualTo(1);
        } finally {
            agent.update("DELETE FROM workflow_logs WHERE workflow_id = ?", id);
            agent.update("DELETE FROM workflows WHERE id = ?", id);
        }
    }

    /**
     * 越权面：agent 账号写作战部属主表（sessions）被数据库层拒绝（42501）。
     */
    @Test
    void agentAccount_cannotWriteDaOwnedTable() {
        Assumptions.assumeTrue(AGENT_URL != null && AGENT_USER != null && AGENT_PASSWORD != null,
                "PG 集成环境未注入（DA_PG_TEST_AGENT_*）——部署面承载，显式 SKIP");
        JdbcTemplate agent = jdbc(AGENT_URL, AGENT_USER, AGENT_PASSWORD);
        // SQLState 应从 PSQLException.getSQLState() 读取，不在 message 中
        assertThatThrownBy(() -> agent.update(
                "INSERT INTO sessions (id) VALUES ('grant-violation-probe')"))
                .isInstanceOf(org.springframework.dao.DataAccessException.class)
                .extracting(ex -> ex instanceof org.springframework.dao.DataAccessException dae
                        ? sqlStateOf(dae) : Optional.empty())
                .isEqualTo(Optional.of("42501"));
    }

    /**
     * 越权面：作战部账号写 agent 属主表（workflows）被数据库层拒绝。
     */
    @Test
    void daAccount_cannotWriteAgentOwnedTable() {
        Assumptions.assumeTrue(DA_URL != null && DA_USER != null && DA_PASSWORD != null,
                "PG 集成环境未注入（DA_PG_TEST_DA_*）——部署面承载，显式 SKIP");
        JdbcTemplate da = jdbc(DA_URL, DA_USER, DA_PASSWORD);
        assertThatThrownBy(() -> da.update(
                "INSERT INTO workflows (id, session_id, status, started_at) "
                        + "VALUES ('grant-violation-probe', 's', 'completed', now())"))
                .isInstanceOf(org.springframework.dao.DataAccessException.class)
                .extracting(ex -> ex instanceof org.springframework.dao.DataAccessException dae
                        ? sqlStateOf(dae) : Optional.empty())
                .isEqualTo(Optional.of("42501"));
    }

    /**
     * PG 方言承载①：schema 初始化器幂等（重复执行不报错）＋FK 拆除后
     * information_schema 确不存在＋僵尸 running 行收口（failed＋标注）。
     */
    @Test
    void schemaInitializer_idempotentFkDroppedZombieSwept() {
        Assumptions.assumeTrue(AGENT_URL != null && AGENT_USER != null && AGENT_PASSWORD != null,
                "PG 集成环境未注入（DA_PG_TEST_AGENT_*）——部署面承载，显式 SKIP");
        JdbcTemplate agent = jdbc(AGENT_URL, AGENT_USER, AGENT_PASSWORD);
        String zombieId = "grant-zombie-" + System.nanoTime();
        try {
            agent.update("INSERT INTO workflows (id, session_id, status, started_at) "
                    + "VALUES (?, 'grant-zombie', 'running', now() - interval '2 hours')", zombieId);
            com.openjiuwen.da.ownstore.DaAgentSchemaInitializer initializer =
                    new com.openjiuwen.da.ownstore.DaAgentSchemaInitializer(
                            dataSource(AGENT_URL, AGENT_USER, AGENT_PASSWORD));
            initializer.initialize();
            initializer.initialize();
            Integer residualFk = agent.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.table_constraints tc "
                            + "JOIN information_schema.constraint_column_usage ccu "
                            + "ON tc.constraint_name = ccu.constraint_name "
                            + "AND tc.table_schema = ccu.table_schema "
                            + "WHERE tc.constraint_type = 'FOREIGN KEY' "
                            + "AND tc.table_schema = current_schema() "
                            + "AND tc.table_name IN ('session_memory', 'reports') "
                            + "AND ccu.table_name = 'sessions'", Integer.class);
            assertThat(residualFk).as("session_memory/reports 对 sessions 的 FK 应已拆除").isZero();
            assertThat(agent.queryForObject(
                    "SELECT status FROM workflows WHERE id = ?", String.class, zombieId))
                    .isEqualTo("failed");
            assertThat(agent.queryForObject(
                    "SELECT error FROM workflows WHERE id = ?", String.class, zombieId))
                    .contains("writer interrupted at restart");
        } finally {
            agent.update("DELETE FROM workflows WHERE id = ?", zombieId);
        }
    }

    /**
     * PG 方言承载②：KV upsert 面（H2 不承载 ON CONFLICT(k) 列定名）——
     * set 后写覆盖、exclusiveSet 首写原子性。
     */
    @Test
    void kvStore_upsertSemanticsOnPg() {
        Assumptions.assumeTrue(AGENT_URL != null && AGENT_USER != null && AGENT_PASSWORD != null,
                "PG 集成环境未注入（DA_PG_TEST_AGENT_*）——部署面承载，显式 SKIP");
        com.openjiuwen.da.todos.DaAgentTodosKVStore store =
                new com.openjiuwen.da.todos.DaAgentTodosKVStore(
                        dataSource(AGENT_URL, AGENT_USER, AGENT_PASSWORD));
        String key = "grant-kv-{sess-kv}:todo";
        try {
            store.set(key, "v1");
            store.set(key, "v2");
            assertThat(store.get(key)).isEqualTo("v2");
            assertThat(store.exclusiveSet(key, "v3", null)).isFalse();
            assertThat(store.get(key)).isEqualTo("v2");
            assertThat(store.exclusiveSet(key + "-lock", "first", null)).isTrue();
        } finally {
            store.delete(key);
            store.delete(key + "-lock");
        }
    }

    /**
     * PG 方言承载③：skill_usage 按列分写——use_count 递增、生命周期列
     * （source/description）不被触碰（禁整行覆盖的核心安全约束）。
     */
    @Test
    void skillUsage_columnTargetedBump() {
        Assumptions.assumeTrue(AGENT_URL != null && AGENT_USER != null && AGENT_PASSWORD != null,
                "PG 集成环境未注入（DA_PG_TEST_AGENT_*）——部署面承载，显式 SKIP");
        JdbcTemplate agent = jdbc(AGENT_URL, AGENT_USER, AGENT_PASSWORD);
        com.openjiuwen.da.ownstore.DaAgentSkillStore store =
                new com.openjiuwen.da.ownstore.DaAgentSkillStore(
                        dataSource(AGENT_URL, AGENT_USER, AGENT_PASSWORD));
        String name = "grant-bump-skill-" + System.nanoTime();
        String rowId = "row-" + name;
        try {
            agent.update("INSERT INTO agent_skills (id, name, source, description, prompt, is_active, "
                    + "created_at, updated_at) VALUES (?, ?, 'manual', '原始描述', 'p', true, "
                    + "now(), now())", rowId, name);
            store.bumpUsageIfResolved(name);
            store.bumpUsageIfResolved(name);
            assertThat(agent.queryForObject(
                    "SELECT use_count FROM skill_usage WHERE skill_id = ?",
                    Integer.class, rowId)).isEqualTo(2);
            assertThat(agent.queryForObject(
                    "SELECT description FROM agent_skills WHERE id = ?",
                    String.class, rowId)).isEqualTo("原始描述");
        } finally {
            agent.update("DELETE FROM skill_usage WHERE skill_id = ?", rowId);
            agent.update("DELETE FROM agent_skills WHERE id = ?", rowId);
        }
    }

    /**
     * da 账号允许面探针：对 agent 属主表 workflows 可读（GRANT SELECT——
     * DA 侧回读执行记录的授权面）。
     */
    @Test
    void daAccount_readsAgentOwnedTable() {
        Assumptions.assumeTrue(DA_URL != null && DA_USER != null && DA_PASSWORD != null,
                "PG 集成环境未注入（DA_PG_TEST_DA_*）——部署面承载，显式 SKIP");
        JdbcTemplate da = jdbc(DA_URL, DA_USER, DA_PASSWORD);
        Integer count = da.queryForObject("SELECT COUNT(*) FROM workflows", Integer.class);
        assertThat(count).isNotNull();
    }

    private static javax.sql.DataSource dataSource(final String url, final String user,
            final String password) {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(url);
        dataSource.setUsername(user);
        dataSource.setPassword(password);
        return dataSource;
    }

    private static JdbcTemplate jdbc(final String url, final String user, final String password) {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(url);
        dataSource.setUsername(user);
        dataSource.setPassword(password);
        return new JdbcTemplate(dataSource);
    }

    /**
     * 从 Spring JDBC 异常提取 SQLState（使用模式匹配，无需显式强转）。
     *
     * @param ex Spring JDBC 异常
     * @return SQLState（cause 非 SQLException 或 SQLState 缺席时为空）
     */
    private static Optional<String> sqlStateOf(final org.springframework.dao.DataAccessException ex) {
        return ex.getCause() instanceof java.sql.SQLException sql
                ? Optional.ofNullable(sql.getSQLState())
                : Optional.empty();
    }
}

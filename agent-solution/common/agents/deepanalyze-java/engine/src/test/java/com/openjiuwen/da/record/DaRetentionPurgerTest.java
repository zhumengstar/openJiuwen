/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.ownstore.DaReportRepo;
import com.openjiuwen.da.ownstore.DaSessionMemoryRepo;
import com.openjiuwen.da.ownstore.DaWorkflowRepo;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;

/**
 * DaRetentionPurger 单测（L2 §7.4）：过期判定走各 repo 删除面、
 * agent_todos「所属会话无执行记录」判据、record.enabled=false 时
 * agent_todos 不自洁（防误删门控）、retention<=0 关闭态。
 *
 * @since 0.1.4
 */
public class DaRetentionPurgerTest {
    private JdbcTemplate jdbc;

    private CountingWorkflowRepo workflowRepo;

    private CountingReportRepo reportRepo;

    private CountingMemoryRepo memoryRepo;

    /**
     * 建等价 schema（agent_todos＋workflows——孤儿判据的两张面）。
     */
    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.h2.Driver");
        dataSource.setUrl("jdbc:h2:mem:daretention;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"
                + ";DATABASE_TO_LOWER=TRUE");
        JdbcTemplate ddl = new JdbcTemplate(dataSource);
        ddl.execute("DROP ALL OBJECTS");
        ddl.execute("CREATE TABLE agent_todos (k TEXT PRIMARY KEY, v TEXT, expires_at TIMESTAMP)");
        ddl.execute("CREATE TABLE workflows (id TEXT PRIMARY KEY, session_id TEXT, status TEXT)");
        jdbc = ddl;
        workflowRepo = new CountingWorkflowRepo();
        reportRepo = new CountingReportRepo();
        memoryRepo = new CountingMemoryRepo();
    }

    /**
     * record.enabled=true：孤儿待办（会话无 workflows 行）被删、有记录会话
     * 的待办保留；三 repo 删除面各被调用一次。
     */
    @Test
    void purge_cutsOrphanTodosAndCallsRepoDeletes() {
        jdbc.update("INSERT INTO agent_todos (k, v) VALUES ('tenant-a:sess-gone:todo', 'x')");
        jdbc.update("INSERT INTO agent_todos (k, v) VALUES ('tenant-a:sess-live:todo', 'y')");
        jdbc.update("INSERT INTO workflows (id, session_id, status) VALUES ('w1', 'sess-live', 'completed')");
        DaRetentionPurger purger = new DaRetentionPurger(
                workflowRepo, reportRepo, memoryRepo,
                jdbc.getDataSource(), 30, true);
        purger.purge();
        assertThat(workflowRepo.deleted).isEqualTo(1);
        assertThat(reportRepo.deleted).isEqualTo(1);
        assertThat(memoryRepo.deleted).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_todos WHERE k LIKE '%sess-gone%'", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_todos WHERE k LIKE '%sess-live%'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void purge_sessionBoundaries_deletesNonExactSuffixes() {
        jdbc.update("INSERT INTO agent_todos (k, v) VALUES ('tenant:sess-live:todo', 'exact')");
        jdbc.update("INSERT INTO agent_todos (k, v) VALUES ('tenant:sess-live-extra:todo', 'suffix')");
        jdbc.update("INSERT INTO agent_todos (k, v) VALUES ('tenant:pre-sess-live:todo', 'prefix')");
        jdbc.update("INSERT INTO workflows (id, session_id, status) VALUES ('w1', 'sess-live', 'completed')");

        purgeWithRecord();

        assertThat(countTodos()).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_todos WHERE k = 'tenant:sess-live:todo'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void purge_withoutTenant_matchesBareSessionKey() {
        jdbc.update("INSERT INTO agent_todos (k, v) VALUES ('sess-live:todo', 'exact')");
        jdbc.update("INSERT INTO agent_todos (k, v) VALUES ('pre-sess-live:todo', 'prefix')");
        jdbc.update("INSERT INTO workflows (id, session_id, status) VALUES ('w1', 'sess-live', 'completed')");

        purgeWithRecord();

        assertThat(countTodos()).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_todos WHERE k = 'sess-live:todo'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void purge_percentSessionId_doesNotTreatItAsWildcard() {
        jdbc.update("INSERT INTO agent_todos (k, v) VALUES ('tenant:a%b:todo', 'exact')");
        jdbc.update("INSERT INTO agent_todos (k, v) VALUES ('tenant:aXb:todo', 'wildcard')");
        jdbc.update("INSERT INTO workflows (id, session_id, status) VALUES ('w1', 'a%b', 'completed')");

        purgeWithRecord();

        assertThat(countTodos()).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_todos WHERE k = 'tenant:a%b:todo'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void purge_underscoreSessionId_doesNotTreatItAsWildcard() {
        jdbc.update("INSERT INTO agent_todos (k, v) VALUES ('tenant:a_b:todo', 'exact')");
        jdbc.update("INSERT INTO agent_todos (k, v) VALUES ('tenant:aXb:todo', 'wildcard')");
        jdbc.update("INSERT INTO workflows (id, session_id, status) VALUES ('w1', 'a_b', 'completed')");

        purgeWithRecord();

        assertThat(countTodos()).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_todos WHERE k = 'tenant:a_b:todo'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void purge_colonSessionId_deletesExtendedSessionVariant() {
        jdbc.update("INSERT INTO agent_todos (k, v) VALUES ('tenant:a:b:todo', 'exact')");
        jdbc.update("INSERT INTO agent_todos (k, v) VALUES ('tenant:a:b-extra:todo', 'suffix')");
        jdbc.update("INSERT INTO workflows (id, session_id, status) VALUES ('w1', 'a:b', 'completed')");

        purgeWithRecord();

        assertThat(countTodos()).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_todos WHERE k = 'tenant:a:b:todo'", Integer.class))
                .isEqualTo(1);
    }

    private void purgeWithRecord() {
        new DaRetentionPurger(workflowRepo, reportRepo, memoryRepo,
                jdbc.getDataSource(), 30, true).purge();
    }

    private int countTodos() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM agent_todos", Integer.class);
    }

    /**
     * record.enabled=false：agent_todos 不自洁（写机制缺席时 workflows 恒无
     * 行、判据恒真会误删活动会话待办——L2 §3.8 门控）。
     */
    @Test
    void purge_recordDisabled_skipsTodos() {
        jdbc.update("INSERT INTO agent_todos (k, v) VALUES ('tenant-a:sess-any:todo', 'x')");
        DaRetentionPurger purger = new DaRetentionPurger(
                workflowRepo, reportRepo, memoryRepo,
                jdbc.getDataSource(), 30, false);
        purger.purge();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_todos", Integer.class))
                .isEqualTo(1);
    }

    /**
     * retention<=0：关闭态零动作。
     */
    @Test
    void purge_disabledRetention_noop() {
        DaRetentionPurger purger = new DaRetentionPurger(
                workflowRepo, reportRepo, memoryRepo,
                jdbc.getDataSource(), 0, true);
        purger.purge();
        assertThat(workflowRepo.deleted).isZero();
        assertThat(reportRepo.deleted).isZero();
        assertThat(memoryRepo.deleted).isZero();
    }

    /**
     * workflows 仓储桩（记录删除调用次数）。
     */
    private static final class CountingWorkflowRepo extends DaWorkflowRepo {
        private int deleted;

        private CountingWorkflowRepo() {
            super(new DriverManagerDataSource());
        }

        @Override
        public int deleteTerminalOlderThan(final Instant cutoff) {
            return ++deleted;
        }
    }

    /**
     * reports 仓储桩。
     */
    private static final class CountingReportRepo extends DaReportRepo {
        private int deleted;

        private CountingReportRepo() {
            super(new DriverManagerDataSource());
        }

        @Override
        public int deleteOlderThan(final Instant cutoff) {
            return ++deleted;
        }
    }

    /**
     * session_memory 仓储桩。
     */
    private static final class CountingMemoryRepo extends DaSessionMemoryRepo {
        private int deleted;

        private CountingMemoryRepo() {
            super(new DriverManagerDataSource());
        }

        @Override
        public int deleteOlderThan(final Instant cutoff) {
            return ++deleted;
        }
    }
}

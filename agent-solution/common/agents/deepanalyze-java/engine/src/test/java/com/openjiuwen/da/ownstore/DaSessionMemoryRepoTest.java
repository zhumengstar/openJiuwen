/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.ownstore;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.List;

/**
 * DaSessionMemoryRepo 单测：单调守卫 SQL 形状契约（L2 §3.3 v3——H2 不
 * 承载 PG 方言 ON CONFLICT DO UPDATE，守卫语义经形状断言：updated_at
 * 绑入队时刻参数、谓词比较、禁 now()）＋保留期自洁的等价 schema 执行。
 *
 * @since 0.1.4
 */
public class DaSessionMemoryRepoTest {
    private JdbcTemplate jdbc;

    private DaSessionMemoryRepo repo;

    /**
     * 建等价 schema（session_memory 无 tenant 列——TS 039 parity）。
     */
    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.h2.Driver");
        dataSource.setUrl("jdbc:h2:mem:darecordmemory;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"
                + ";DATABASE_TO_LOWER=TRUE");
        JdbcTemplate ddl = new JdbcTemplate(dataSource);
        ddl.execute("DROP ALL OBJECTS");
        ddl.execute("CREATE TABLE session_memory (id TEXT PRIMARY KEY, session_id TEXT UNIQUE, "
                + "content TEXT, token_count INTEGER, updated_at TIMESTAMP)");
        repo = new DaSessionMemoryRepo(dataSource);
        jdbc = ddl;
    }

    /**
     * 守卫形状契约：updated_at 绑第 5 占位参数（入队时刻）、SET/谓词均走
     * EXCLUDED.updated_at、禁 now()（写库时刻绑定会让滞留旧写的 EXCLUDED
     * 时刻反而更新、谓词恒真、守卫失效——L2 v2 第 4 点）。
     */
    @Test
    void upsertSql_bindsEnqueueTimestampWithMonotonicPredicate() {
        assertThat(DaSessionMemoryRepo.UPSERT_SQL)
                .contains("updated_at) VALUES (?, ?, ?, ?, ?)")
                .contains("updated_at = EXCLUDED.updated_at")
                .contains("WHERE session_memory.updated_at <= EXCLUDED.updated_at")
                .doesNotContain("now()");
    }

    /**
     * 保留期自洁：截止时刻前的行被删、之后的保留（updated_at 谓词面）。
     */
    @Test
    void deleteOlderThan_cutsByUpdatedTimestamp() {
        jdbc.update("INSERT INTO session_memory (id, session_id, content, token_count, updated_at) "
                + "VALUES ('m1', 'sess-old', 'old', 1, '2026-10-01 00:00:00')");
        jdbc.update("INSERT INTO session_memory (id, session_id, content, token_count, updated_at) "
                + "VALUES ('m2', 'sess-new', 'new', 1, '2026-10-17 00:00:00')");
        int deleted = repo.deleteOlderThan(Instant.parse("2026-10-10T00:00:00Z"));
        assertThat(deleted).isEqualTo(1);
        List<String> remaining = jdbc.query(
                "SELECT session_id FROM session_memory", (rs, rowNum) -> rs.getString(1));
        assertThat(remaining).containsExactly("sess-new");
    }
}

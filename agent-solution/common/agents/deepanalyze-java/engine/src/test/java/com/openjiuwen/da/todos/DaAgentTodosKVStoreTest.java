/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.todos;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;

/**
 * DaAgentTodosKVStore 单测（L2 §7.4）：读取/删除/前缀/批量/TTL 面语义。
 * H2 2.2 不承载 PG 方言 {@code ON CONFLICT (k)}（带列定名，实测两种形态
 * 均拒）——set 覆盖与 exclusiveSet 原子性两个 upsert 面归 PG 集成面
 * （DaGrantScriptIntegrationTest 同环境承载），种子行经直插。
 *
 * @since 0.1.4
 */
public class DaAgentTodosKVStoreTest {
    private DaAgentTodosKVStore store;

    private JdbcTemplate jdbc;

    /**
     * 建等价 schema 并经直插种入基础行（upsert 方言面不在 H2 走）。
     */
    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.h2.Driver");
        dataSource.setUrl("jdbc:h2:mem:datodos;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"
                + ";DATABASE_TO_LOWER=TRUE");
        JdbcTemplate ddl = new JdbcTemplate(dataSource);
        ddl.execute("DROP ALL OBJECTS");
        ddl.execute("CREATE TABLE agent_todos (k TEXT PRIMARY KEY, v TEXT, expires_at TIMESTAMP)");
        store = new DaAgentTodosKVStore(dataSource);
        jdbc = ddl;
        for (int i = 0; i < 5; i++) {
            ddl.update("INSERT INTO agent_todos (k, v) VALUES (?, ?)",
                    "tenant-a{sess-" + i + "}:todo", "v" + i);
        }
    }

    /**
     * 读取面：get/isExists 命中与缺失。
     */
    @Test
    void getAndExists_hitAndMiss() {
        assertThat(store.get("tenant-a{sess-0}:todo")).isEqualTo("v0");
        assertThat(store.isExists("tenant-a{sess-1}:todo")).isTrue();
        assertThat(store.get("absent")).isNull();
        assertThat(store.isExists("absent")).isFalse();
    }

    /**
     * 删除面：delete 单键。
     */
    @Test
    void delete_removesRow() {
        store.delete("tenant-a{sess-0}:todo");
        assertThat(store.isExists("tenant-a{sess-0}:todo")).isFalse();
    }

    /**
     * 前缀面：getByPrefix 收集、deleteByPrefix 限量删除（count 上限）与全删。
     */
    @Test
    void prefixOperations_boundedDelete() {
        assertThat(store.getByPrefix("tenant-a{sess-")).hasSize(5);
        store.deleteByPrefix("tenant-a{sess-", 2);
        assertThat(store.getByPrefix("tenant-a{sess-")).hasSize(3);
        store.deleteByPrefix("tenant-a{sess-", null);
        assertThat(store.getByPrefix("tenant-a{sess-")).isEmpty();
    }

    /**
     * 批量面：mget 对位（缺失为 null）、batchDelete 计数与 count 上限。
     */
    @Test
    void multiOperations_countBounds() {
        List<Object> values = store.mget(List.of("tenant-a{sess-0}:todo", "absent",
                "tenant-a{sess-2}:todo"));
        assertThat(values.get(0)).isEqualTo("v0");
        assertThat(values.get(1)).isNull();
        assertThat(values.get(2)).isEqualTo("v2");
        assertThat(store.batchDelete(List.of("tenant-a{sess-0}:todo",
                "tenant-a{sess-1}:todo", "tenant-a{sess-2}:todo"), 2)).isEqualTo(2);
        assertThat(store.isExists("tenant-a{sess-2}:todo")).isTrue();
    }

    /**
     * TTL 读面：expires_at 已过的行读取面视为不存在；refreshTtl 顺延复活。
     */
    @Test
    void expiryReadFace_andRefreshTtlRevives() {
        jdbc.update("UPDATE agent_todos SET expires_at = '2000-01-01 00:00:00' "
                + "WHERE k = 'tenant-a{sess-0}:todo'");
        assertThat(store.get("tenant-a{sess-0}:todo")).isNull();
        assertThat(store.isExists("tenant-a{sess-0}:todo")).isFalse();
        assertThat(store.getByPrefix("tenant-a{sess-0}")).isEmpty();
        store.refreshTtl(List.of("tenant-a{sess-0}:todo"), java.time.Duration.ofSeconds(600));
        assertThat(store.isExists("tenant-a{sess-0}:todo")).isTrue();
    }
}

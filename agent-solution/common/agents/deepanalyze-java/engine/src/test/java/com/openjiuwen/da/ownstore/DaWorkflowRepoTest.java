/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.ownstore;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

/**
 * DaWorkflowRepo.insertStarted SQL 形状契约单测（H2 不承载 PG 方言
 * ON CONFLICT——经录制代理断言语句形状与参数绑定次序）：goal/agent_count
 * 补齐写入（前端卡片字段——069 共库口径下 DA 直读）、taskId 双落
 * a2a_task_id 与 parent_task_id、同 id 幂等（ON CONFLICT DO NOTHING）。
 *
 * @since 0.1.4
 */
class DaWorkflowRepoTest {
    private List<String> preparedSql;

    private Map<Integer, Object> boundParams;

    private DaWorkflowRepo repo;

    @BeforeEach
    void setUp() {
        preparedSql = new ArrayList<>();
        boundParams = new LinkedHashMap<>();
        repo = new DaWorkflowRepo(recordingDataSource());
    }

    @Test
    void insertStarted_sqlShape_coversGoalAgentCountAndDualTaskId() {
        // Given / When：单 Agent 起任务行（goal 取任务输入、agentCount=1）
        repo.insertStarted(new DaWorkflowStart("wf-1", "sess-1", "task-1", null, null,
                "帮我分析财报", 1));
        // Then：语句列集含 goal/agent_count，幂等谓词与写库时刻绑定在场
        assertThat(preparedSql).singleElement().satisfies(sql -> assertThat(sql)
                .contains("goal").contains("agent_count")
                .contains("a2a_task_id").contains("parent_task_id")
                .contains("ON CONFLICT (id) DO NOTHING").contains("now()"));
        // Then：参数次序——taskId 双列承载，goal/agent_count 尾段
        assertThat(boundParams).containsEntry(1, "wf-1").containsEntry(2, "sess-1")
                .containsEntry(3, "task-1").containsEntry(4, "task-1")
                .containsEntry(7, "帮我分析财报").containsEntry(8, 1);
        assertThat(boundParams.get(5)).isNull();
        assertThat(boundParams.get(6)).isNull();
    }

    @Test
    void insertStarted_teamRun_bindsTeamFields() {
        // Given / When：团队起任务行
        repo.insertStarted(new DaWorkflowStart("wf-2", "sess-2", "task-2", "投研组",
                "plan-first", "团队目标", 3));
        // Then
        assertThat(boundParams).containsEntry(5, "投研组").containsEntry(6, "plan-first")
                .containsEntry(7, "团队目标").containsEntry(8, 3);
    }

    private DataSource recordingDataSource() {
        InvocationHandler handler = (proxy, method, args) -> {
            if ("getConnection".equals(method.getName())) {
                return recordingConnection();
            }
            return defaultValue(method.getReturnType());
        };
        Object raw = Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {DataSource.class}, handler);
        if (raw instanceof DataSource ds) {
            return ds;
        }
        throw new IllegalStateException("proxy not DataSource");
    }

    private Connection recordingConnection() {
        InvocationHandler handler = (proxy, method, args) -> {
            if ("prepareStatement".equals(method.getName())) {
                preparedSql.add(String.valueOf(args[0]));
                return recordingStatement(proxy);
            }
            if ("getMetaData".equals(method.getName())) {
                return Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[] {java.sql.DatabaseMetaData.class},
                        (meta, metaMethod, metaArgs) -> String.class.equals(metaMethod.getReturnType())
                                ? "" : defaultValue(metaMethod.getReturnType()));
            }
            return defaultValue(method.getReturnType());
        };
        Object raw = Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {Connection.class}, handler);
        if (raw instanceof Connection conn) {
            return conn;
        }
        throw new IllegalStateException("proxy not Connection");
    }

    private PreparedStatement recordingStatement(final Object connection) {
        InvocationHandler handler = (proxy, method, args) -> {
            if (method.getName().startsWith("set") && args != null && args.length >= 2
                    && args[0] instanceof Integer index) {
                boundParams.put(index, "setNull".equals(method.getName()) ? null : args[1]);
            }
            if ("getConnection".equals(method.getName())) {
                return connection;
            }
            if ("getParameterMetaData".equals(method.getName())) {
                return stubParameterMetaData();
            }
            return defaultValue(method.getReturnType());
        };
        Object raw = Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {PreparedStatement.class}, handler);
        if (raw instanceof PreparedStatement ps) {
            return ps;
        }
        throw new IllegalStateException("proxy not PreparedStatement");
    }

    private java.sql.ParameterMetaData stubParameterMetaData() {
        Object raw = Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {java.sql.ParameterMetaData.class},
                (proxy, method, args) -> defaultValue(method.getReturnType()));
        if (raw instanceof java.sql.ParameterMetaData pmd) {
            return pmd;
        }
        throw new IllegalStateException("proxy not ParameterMetaData");
    }

    private static Object defaultValue(final Class<?> type) {
        if (!type.isPrimitive()) {
            return type.cast(null);
        }
        if (boolean.class.equals(type)) {
            return Boolean.FALSE;
        }
        if (long.class.equals(type)) {
            return 0L;
        }
        return 0;
    }
}

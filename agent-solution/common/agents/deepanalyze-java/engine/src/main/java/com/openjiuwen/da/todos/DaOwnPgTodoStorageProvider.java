/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.todos;

import com.openjiuwen.harness.tools.KvTodoStorage;
import com.openjiuwen.harness.tools.TodoStorage;
import com.openjiuwen.harness.tools.TodoStorageProvider;

import java.time.Duration;
import java.util.Map;

/**
 * 宿主自有 PG 待办存储 provider（FEAT-069 §3.6/§4.6）——SPI 注册类型
 * {@code da_own_pg}（D1 生效条件），core 零改动经 ServiceLoader 发现。
 *
 * <p>conf 消费：{@code ttlSeconds}（数字，可缺省）与 {@code ttl}（
 * ISO-8601，可缺省）任一在场即构造带 TTL 的 KvTodoStorage（要求
 * ExpirableKVStore——DaAgentTodosKVStore 已实现）；DataSource 经静态桥
 * 交接（ServiceLoader 无参实例化所迫，已声明偏差）。</p>
 *
 * @since 0.1.4
 */
public class DaOwnPgTodoStorageProvider implements TodoStorageProvider {
    /** SPI 类型名（deepanalyze.task-loop.todo-storage 的取值）。 */
    public static final String TYPE_NAME = "da_own_pg";

    /**
     * 类型名。
     *
     * @return da_own_pg
     */
    @Override
    public String typeName() {
        return TYPE_NAME;
    }

    /**
     * 创建待办存储。
     *
     * @param conf todoStorageConfig 合并配置（含可选 TTL 键）
     * @return KvTodoStorage 包装的 agent_todos 承载
     */
    @Override
    public TodoStorage create(final Map<String, Object> conf) {
        DaAgentTodosKVStore store = new DaAgentTodosKVStore(DaOwnDataSourceBridge.get());
        java.util.function.Supplier<TodoStorage> plain = () -> new KvTodoStorage(store);
        return resolveTtl(conf)
                .<TodoStorage>map(ttl -> new KvTodoStorage(store, ttl, true))
                .orElseGet(plain);
    }

    private static java.util.Optional<Duration> resolveTtl(final Map<String, Object> conf) {
        Object seconds = conf.get("ttlSeconds");
        if (seconds instanceof Number number && number.longValue() > 0) {
            return java.util.Optional.of(Duration.ofSeconds(number.longValue()));
        }
        Object iso = conf.get("ttl");
        if (iso instanceof String text && !text.isBlank()) {
            return java.util.Optional.of(Duration.parse(text));
        }
        return java.util.Optional.empty();
    }
}

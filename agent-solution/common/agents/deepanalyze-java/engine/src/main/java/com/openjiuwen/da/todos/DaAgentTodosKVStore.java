/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.todos;

import com.openjiuwen.spi.store.BaseKVStore;
import com.openjiuwen.spi.store.ExpirableKVStore;
import com.openjiuwen.spi.store.KVStorePipeline;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

/**
 * agent_todos 表的 KV 承载（FEAT-069 §3.6/§4.6）——表 agent_todos(k,v,
 * expires_at)，键 {租户}{sessionId}:todo（core KvTodoStorage.buildKey
 * 口径），值为待办清单 JSON。
 *
 * <p>upsert 用 ON CONFLICT (k) DO UPDATE（PG 方言）；exclusiveSet 用
 * ON CONFLICT DO NOTHING 原子实现；TTL 经 expires_at 列承载（未配置
 * TTL 的读写路径不触碰过期语义）。core DbBasedKVStore 为 MySQL 方言
 * 且列容不符，故宿主侧自实现（L2 §1.3 事实 4）。</p>
 *
 * @since 0.1.4
 */
public class DaAgentTodosKVStore extends BaseKVStore implements ExpirableKVStore {
    private final JdbcTemplate jdbc;

    /**
     * 构造 KV 承载。
     *
     * @param dataSource agent 账号读写数据源
     */
    public DaAgentTodosKVStore(final DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    /**
     * 写入（无 TTL——v 为 JSON 文本或任意可字符串化值）。
     *
     * @param key 键
     * @param value 值
     */
    @Override
    public void set(final String key, final Object value) {
        jdbc.update("INSERT INTO agent_todos (k, v) VALUES (?, ?) "
                + "ON CONFLICT (k) DO UPDATE SET v = EXCLUDED.v, expires_at = NULL",
                key, String.valueOf(value));
    }

    /**
     * 带 TTL 写入（expires_at 承载；到期行读取面按 DB 时间判定）。
     *
     * @param key 键
     * @param value 值
     * @param ttl 存活时长
     */
    @Override
    public void set(final String key, final Object value, final java.time.Duration ttl) {
        jdbc.update("INSERT INTO agent_todos (k, v, expires_at) VALUES (?, ?, ?) "
                        + "ON CONFLICT (k) DO UPDATE SET v = EXCLUDED.v, expires_at = EXCLUDED.expires_at",
                key, String.valueOf(value), Timestamp.from(Instant.now().plus(ttl)));
    }

    /**
     * 原子独占写（存在则不动）。
     *
     * @param key 键
     * @param value 值
     * @param ttlSeconds TTL 秒数（可 null）
     * @return 写入成功为 true（键已存在为 false）
     */
    @Override
    public boolean exclusiveSet(final String key, final Object value, final Integer ttlSeconds) {
        Timestamp expiresAt = ttlSeconds == null ? null
                : Timestamp.from(Instant.now().plusSeconds(ttlSeconds));
        int inserted = jdbc.update("INSERT INTO agent_todos (k, v, expires_at) VALUES (?, ?, ?) "
                + "ON CONFLICT (k) DO NOTHING", key, String.valueOf(value), expiresAt);
        return inserted > 0;
    }

    /**
     * 读取（过期行视为不存在）。
     *
     * @param key 键
     * @return 值（无/过期为 null）
     */
    @Override
    public Object get(final String key) {
        return jdbc.query("SELECT v FROM agent_todos WHERE k = ? "
                + "AND (expires_at IS NULL OR expires_at > now())",
                rs -> rs.next() ? rs.getString(1) : null, key);
    }

    /**
     * 存在性（过期行视为不存在）。
     *
     * @param key 键
     * @return 存在为 true
     */
    @Override
    public boolean isExists(final String key) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM agent_todos WHERE k = ? "
                + "AND (expires_at IS NULL OR expires_at > now())", Integer.class, key);
        return count != null && count > 0;
    }

    /**
     * 删除。
     *
     * @param key 键
     */
    @Override
    public void delete(final String key) {
        jdbc.update("DELETE FROM agent_todos WHERE k = ?", key);
    }

    /**
     * 前缀读取（过期行排除）。
     *
     * @param prefix 前缀
     * @return 键值映射
     */
    @Override
    public Map<String, Object> getByPrefix(final String prefix) {
        return jdbc.query("SELECT k, v FROM agent_todos WHERE k LIKE ? "
                + "AND (expires_at IS NULL OR expires_at > now())", rs -> {
            Map<String, Object> result = new HashMap<>();
            while (rs.next()) {
                result.put(rs.getString(1), rs.getString(2));
            }
            return result;
        }, prefix + "%");
    }

    /**
     * 前缀删除（count 可空——全删）。
     *
     * @param prefix 前缀
     * @param count 上限（可 null）
     */
    @Override
    public void deleteByPrefix(final String prefix, final Integer count) {
        if (count == null) {
            jdbc.update("DELETE FROM agent_todos WHERE k LIKE ?", prefix + "%");
            return;
        }
        jdbc.update("DELETE FROM agent_todos WHERE k IN (SELECT k FROM agent_todos "
                + "WHERE k LIKE ? LIMIT ?)", prefix + "%", count);
    }

    /**
     * 批量读取（过期行排除）。
     *
     * @param keys 键列表
     * @return 值列表（对位；无/过期为 null）
     */
    @Override
    public List<Object> mget(final List<String> keys) {
        return keys.stream().map(this::get).collect(java.util.stream.Collectors.toList());
    }

    /**
     * 批量删除。
     *
     * @param keys 键列表
     * @param count 上限（可 null）
     * @return 删除数
     */
    @Override
    public int batchDelete(final List<String> keys, final Integer count) {
        int deleted = 0;
        List<String> target = count == null ? keys : keys.subList(0, Math.min(count, keys.size()));
        for (String key : target) {
            deleted += jdbc.update("DELETE FROM agent_todos WHERE k = ?", key);
        }
        return deleted;
    }

    /**
     * 管道面（无批量优化——ops 逐条应用，读类操作返回 null；等价语义，
     * 无静默丢弃）。
     *
     * @return 管道
     */
    @Override
    public KVStorePipeline pipeline() {
        return new KVStorePipeline(ops -> {
            List<Object> results = new java.util.ArrayList<>(ops.size());
            for (Object rawOp : ops) {
                // 管道 op 外部契约为数组——经反射承载（不落数组类型字面，
                // 先例 readTextArray）
                if (rawOp == null || !rawOp.getClass().isArray()
                        || java.lang.reflect.Array.getLength(rawOp) < 3) {
                    results.add(null);
                    continue;
                }
                String opType = String.valueOf(java.lang.reflect.Array.get(rawOp, 0));
                Object argKey = java.lang.reflect.Array.get(rawOp, 1);
                if ("set".equals(opType)) {
                    set(String.valueOf(argKey), java.lang.reflect.Array.get(rawOp, 2));
                    results.add(null);
                } else if ("delete".equals(opType)) {
                    delete(String.valueOf(argKey));
                    results.add(null);
                } else if ("isExists".equals(opType) || "exists".equals(opType)) {
                    results.add(Boolean.valueOf(isExists(String.valueOf(argKey))));
                } else if ("get".equals(opType)) {
                    results.add(get(String.valueOf(argKey)));
                } else {
                    results.add(null);
                }
            }
            return results;
        });
    }

    /**
     * 刷新 TTL（expires_at 顺延）。
     *
     * @param keys 键列表
     * @param ttl 新存活时长
     */
    @Override
    public void refreshTtl(final List<String> keys, final java.time.Duration ttl) {
        Timestamp expiresAt = Timestamp.from(Instant.now().plus(ttl));
        for (String key : keys) {
            jdbc.update("UPDATE agent_todos SET expires_at = ? WHERE k = ?", expiresAt, key);
        }
    }
}

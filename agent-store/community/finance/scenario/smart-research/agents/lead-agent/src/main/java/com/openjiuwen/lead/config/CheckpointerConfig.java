/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.config;

import com.openjiuwen.core.session.checkpointer.Checkpointer;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import redis.clients.jedis.exceptions.JedisException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * CheckpointerConfig — 把 agent-core 的默认 checkpointer 从 InMemory 换成 Redis 持久化。
 * 
 * <p><b>问题</b>：agent-core 默认 InMemoryCheckpointer（进程内），DeepAgent 对话记忆（messages 历史 +
 * DeepAgentState plan/todo）全在内存，lead 重启即丢 → DeepAgent 失忆（同会话问"之前写完了吗"说不记得），
 * 且与 lead DB 章节正文（chapter_chN）两套存储不同步。
 * 
 * <p><b>为什么用 Redis 而非 MySQL</b>：agent-core 的 DbBasedKVStore 用 H2 方言（CLOB 建表 + MERGE INTO 写入），
 * MySQL 不兼容（建表报 CLOB 语法错误、写入报 MERGE INTO 语法错误）。agent-core 无 MySQL 专用 KV store 实现。
 * RedisCheckpointer 原生支持、无 SQL 方言问题、value 无长度限制。
 * 
 * <p><b>修复</b>：lead 启动时用 CheckpointerFactory.create("redis", conf) 构造 RedisCheckpointer，
 * setDefaultCheckpointer 注入为默认。之后每个 AgentSession 创建时取工厂默认 → Redis。
 * agent-core 每轮 saveContexts 存 session.state（含对话历史+DeepAgentState）到 redis，重启 preAgentExecute 恢复。
 * 
 * <p><b>配置</b>：读 env REDIS_URL（默认 redis://localhost:6379）。无密码。
 * <p><b>影响范围</b>：仅 internal://example.internal 报告写作 Agent（走 lead 进程内 Runner）。A2A 子智能体独立进程不受影响。
 * <p><b>联动</b>：对话记忆（摘要级）← redis 恢复；章节正文全文 ← lead DB chapter_chN（ChapterContentLoader）。
 *
 * @since v1.0.0
 */
@Configuration
public class CheckpointerConfig {
    private static final Logger log = LoggerFactory.getLogger(CheckpointerConfig.class);

    /**
     * 执行 installRedisCheckpointer 相关逻辑。
     */
    @PostConstruct
    public void installRedisCheckpointer() {
        String redisUrl = System.getenv("REDIS_URL");
        if (redisUrl == null || redisUrl.isBlank()) {
            redisUrl = "redis://localhost:6379";
        }
        log.info("[CheckpointerConfig] @PostConstruct invoked, REDIS_URL={}", redisUrl);
        try {
            // RedisCheckpointer.Provider 从 conf 读 connection.url 构造 RedisCheckpointer
            Map<String, Object> connection = new LinkedHashMap<>();
            connection.put("url", redisUrl);
            Map<String, Object> conf = new LinkedHashMap<>();
            conf.put("connection", connection);
            Checkpointer checkpointer = CheckpointerFactory.create("redis", conf);
            CheckpointerFactory.setDefaultCheckpointer(checkpointer);
            log.info("agent-core default checkpointer switched to RedisCheckpointer ({}), DeepAgent conversation "
                    + "memory will be persisted", redisUrl);
        } catch (IllegalArgumentException | JedisException e) {
            // 边界兜底：Redis 连接串非法或 Jedis 客户端构造失败，回退 InMemory
            log.error("install RedisCheckpointer failed, fall back to InMemoryCheckpointer (conversation memory lost "
                    + "on restart): {}", e.getMessage(), e);
        }
    }
}

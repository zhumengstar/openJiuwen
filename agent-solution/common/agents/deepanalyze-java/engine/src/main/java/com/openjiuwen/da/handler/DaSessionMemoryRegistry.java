/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.handler;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话记忆注册表（conversationId 键控，进程内）。
 *
 * <p>建档在任务入口（DaAgentHandler.beforeTask 持有 ServeRequest；metadata 键
 * da.run.session_memory 由受理侧自 session_memory 表现读透传），消费在
 * DaSessionMemoryRail.beforeInvoke（对当前执行 Agent 的提示词构建器先删后加
 * 会话记忆段落），销档在 Rail 的 afterInvoke。现读不缓存：DA 直改记忆后下次
 * 任务读取即生效。与 DaToolContextRegistry 同构——DA 同会话任务串行（兼容层
 * 单会话单活任务），同键并发覆盖不成立。泄漏边界：建档后若 invoke 未发生
 * （实例创建失败等），条目留待同会话下次任务建档覆盖或销档，按会话有界，
 * 与工具上下文注册表同款可接受形态。</p>
 *
 * @since 0.1.4
 */
public final class DaSessionMemoryRegistry {
    private static final ConcurrentHashMap<String, String> MEMORIES = new ConcurrentHashMap<>();

    private DaSessionMemoryRegistry() {
    }

    /**
     * 建档（同键覆盖——同会话重跑以最新请求为准）。
     *
     * @param conversationId 会话 id
     * @param memory 会话记忆文本（非空）
     */
    public static void register(String conversationId, String memory) {
        MEMORIES.put(conversationId, memory);
    }

    /**
     * 按会话解析记忆。
     *
     * @param conversationId 会话 id
     * @return 记忆文本（未建档为空）
     */
    public static Optional<String> resolve(String conversationId) {
        return Optional.ofNullable(MEMORIES.get(conversationId));
    }

    /**
     * 销档（任务终态调用，防跨任务串味与注册表泄漏）。
     *
     * @param conversationId 会话 id
     */
    public static void unregister(String conversationId) {
        MEMORIES.remove(conversationId);
    }
}

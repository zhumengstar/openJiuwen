/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.handler;

import com.openjiuwen.da.compat.DaRuntimeConfig;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 运行时配置快照注册表（conversationId 键控，进程内）——任务载荷中
 * runtimeConfig 的建档/消费汇合点。
 *
 * <p>建档在任务入口（DaAgentHandler.beforeTask），消费在 DaRuntimeConfigRail
 * beforeInvoke（MCP 快照挂载与 hooks 暂存）。与 DaSessionMemoryRegistry 同构：
 * DA 同会话任务串行（兼容层单会话单活任务），同键并发覆盖不成立；泄漏边界
 * 同款（条目留待同会话下次任务覆盖或销档，按会话有界）。</p>
 *
 * <p>快照内容可能含敏感材料（MCP 凭据）——只进内存注册表，不进日志与事件。</p>
 *
 * @since 0.1.4
 */
public final class DaRuntimeConfigRegistry {
    private static final ConcurrentHashMap<String, DaRuntimeConfig> CONFIGS = new ConcurrentHashMap<>();

    private DaRuntimeConfigRegistry() {
    }

    /**
     * 建档（同键覆盖——同会话重跑以最新请求的快照为准）。
     *
     * @param conversationId 会话 id
     * @param config 运行时配置快照（非空）
     */
    public static void register(String conversationId, DaRuntimeConfig config) {
        CONFIGS.put(conversationId, config);
    }

    /**
     * 按会话解析快照。
     *
     * @param conversationId 会话 id
     * @return 快照（未建档为空）
     */
    public static Optional<DaRuntimeConfig> resolve(String conversationId) {
        return Optional.ofNullable(CONFIGS.get(conversationId));
    }

    /**
     * 销档（由 DaRuntimeConfigRail.uninit 在 Agent 销毁时调用——任务粒度；
     * 同会话后续任务 register 覆盖前先显式清除，防含凭据快照长期驻留）。
     *
     * @param conversationId 会话 id
     */
    public static void unregister(String conversationId) {
        CONFIGS.remove(conversationId);
    }
}

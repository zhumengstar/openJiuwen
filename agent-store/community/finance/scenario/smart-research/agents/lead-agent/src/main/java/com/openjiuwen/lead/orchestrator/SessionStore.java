/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import java.util.Map;

/**
 * 会话上下文的 L2 存储（「会话上下文持久化」）。
 * 
 * <p><b>为什么需要</b>：{@link SessionManager} 原本是纯内存 {@code ConcurrentHashMap}，lead 一重启
 * 会话上下文全丢。丢的东西里有两类是真痛点：①{@code doc:*} —— 用户上传的模板/材料附件的 MinIO
 * 引用，丢了 {@code read_template} 就报「本会话未上传模板文件」，用户以为上传失败要重传；
 * ②{@code __interrupt_endpoint} —— HITL 中断后的子智能体端点，丢了 {@code resume} 报「无待确认的中断」。
 * 
 * <p><b>分层</b>：L1 = {@code SessionManager} 的内存 map（读写热路径，零网络开销）；
 * L2 = 本接口（跨进程重启存活）。读路径 L1 未命中 → 读 L2 并回填 L1。
 * 
 * <p><b>实现约定</b>：
 * <ul>
 *   <li>所有方法**不得抛异常**——会话上下文挂在 chat/upload 的热路径上，存储故障只能降级
 *       （记日志 + 当次读写退化为内存），不能把请求打挂。</li>
 *   <li>值统一按字符串处理（{@code SessionManager} 的 context 本来就是 {@code Map<String,String>}）。</li>
 *   <li>过期由实现负责（Redis 用 TTL）——顺带解决「原本没有任何过期清理、sessions 无界增长」。</li>
 * </ul>
 *
 * @since v1.0.0
 */
public interface SessionStore extends AutoCloseable {
    /**
     * 落一条会话存在标记（含 userId/role 元信息）并刷新 TTL；已存在则只刷新。 
     *
     * @param sessionId 会话ID。
     * @param userId 用户ID。
     * @param role 岗位。
     */
    void ensure(String sessionId, String userId, String role);

    /**
     * 该会话在 L2 是否有记录。 
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    boolean exists(String sessionId);

    /**
     * 写一个上下文字段。 
     *
     * @param sessionId 会话ID。
     * @param field 字段。
     * @param value 值。
     */
    void put(String sessionId, String field, String value);

    /**
     * 读一个上下文字段；无则 null。实现**应顺带刷新 TTL**（refreshOnRead）。 
     *
     * @param sessionId 会话ID。
     * @param field 字段。
     * @return 返回获取的结果。
     */
    String get(String sessionId, String field);

    /**
     * 列出该会话**全部**上下文字段（含元信息键 {@code __meta__}/{@code __user__}/{@code __role__}）。
     * 
     * <p>返回全部而非按前缀过滤：{@code SessionManager} 才是「哪些键算 doc 引用」的口径所有者
     * （它按 {@code doc:} 前缀筛），存储层不重复定义业务前缀。
     *
     * @param sessionId 会话ID。
     * @return 返回全部的结果。
     */
    Map<String, String> all(String sessionId);

    /**
     * 删一个上下文字段。 
     *
     * @param sessionId 会话ID。
     * @param field 字段。
     */
    void remove(String sessionId, String field);

    /**
     * 删掉整个会话在 L2 的记录。 
     *
     * @param sessionId 会话ID。
     */
    void delete(String sessionId);

    @Override
    default void close() {
        // 默认无资源可释放
    }
}

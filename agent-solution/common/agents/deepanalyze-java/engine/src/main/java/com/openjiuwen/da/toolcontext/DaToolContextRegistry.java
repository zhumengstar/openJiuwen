/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * DaToolContext 注册表（conversationId 键控，进程内）。
 *
 * <p>建档在任务入口（DaAgentHandler.beforeTask，持有 ServeRequest），解析在
 * Rail 的 beforeInvoke（经 InvokeInputs.conversationId 回查），销档在 Rail 的
 * afterInvoke。DA 同会话任务串行（兼容层单会话单活任务），同键并发覆盖不成立；
 * 若未来放开同会话并发，此处需改为 taskId 键控。</p>
 *
 * @since 0.1.1
 */
public final class DaToolContextRegistry {
    private static final ConcurrentHashMap<String, DaToolContext> CONTEXTS = new ConcurrentHashMap<>();

    /** 已请求取消的会话（任务建档与销档时清除；长耗时工具轮询此标记协作退出）。 */
    private static final java.util.Set<String> CANCELLED = ConcurrentHashMap.newKeySet();

    private DaToolContextRegistry() {
    }

    /**
     * 建档（同键覆盖——同会话重跑以最新请求为准）。
     *
     * @param context 请求级工具上下文
     */
    public static void register(DaToolContext context) {
        CANCELLED.remove(context.sessionId());
        CONTEXTS.put(context.sessionId(), context);
    }

    /**
     * 以别名建档：工作流成员、委托执行体用独立会话 id 调用模型，其工具仍解析到发起方会话。
     *
     * @param alias 别名会话 id
     * @param context 发起方上下文
     */
    public static void registerAlias(String alias, DaToolContext context) {
        CONTEXTS.put(alias, context);
    }

    /**
     * 按 conversationId 解析上下文。
     *
     * @param conversationId 会话 id
     * @return 上下文（未建档为空）
     */
    public static Optional<DaToolContext> resolve(String conversationId) {
        DaToolContext exact = CONTEXTS.get(conversationId);
        if (exact != null) {
            return Optional.of(exact);
        }
        Optional<DaToolContext> resolved = Optional.empty();
        int longestParentLength = -1;
        for (Map.Entry<String, DaToolContext> registration : CONTEXTS.entrySet()) {
            String parentId = registration.getKey();
            String childPrefix = parentId + "_sub_";
            if (parentId.length() > longestParentLength && conversationId.startsWith(childPrefix)
                    && conversationId.length() > childPrefix.length()) {
                resolved = Optional.of(registration.getValue());
                longestParentLength = parentId.length();
            }
        }
        return resolved;
    }

    /**
     * 销档（任务终态调用，防跨任务串味与注册表泄漏）。
     *
     * @param conversationId 会话 id
     */
    public static void unregister(String conversationId) {
        CONTEXTS.remove(conversationId);
        CANCELLED.remove(conversationId);
    }

    /**
     * 标记会话的在途任务已被请求取消（控制面取消端点调用）。只对在册会话生效，避免无任务时残留标记。
     *
     * @param conversationId 会话 id
     */
    public static void markCancelled(String conversationId) {
        if (conversationId != null && CONTEXTS.containsKey(conversationId)) {
            CANCELLED.add(conversationId);
        }
    }

    /**
     * 当前工具调用所属会话是否已被请求取消（工具体内轮询）。
     *
     * @return 已请求取消为 true；窗口外恒 false
     */
    public static boolean isCurrentCancelled() {
        return DaToolContextHolder.get().map(context -> isCancelled(context.sessionId())).orElse(false);
    }

    /**
     * 指定会话是否已被请求取消（子 agent 在自己的线程里按发起方会话轮询）。
     *
     * @param sessionId 会话 id
     * @return 已请求取消为 true
     */
    public static boolean isCancelled(String sessionId) {
        return sessionId != null && CANCELLED.contains(sessionId);
    }

    /**
     * 发起方任务是否仍在进行：会话未被请求取消，且仍登记着该上下文（任务结束即注销，取消标记随之清除）。
     *
     * @param context 发起方上下文
     * @return 仍在进行为 true
     */
    public static boolean isActive(DaToolContext context) {
        return !isCancelled(context.sessionId()) && context.equals(CONTEXTS.get(context.sessionId()));
    }

    /**
     * 等待阻塞的工具工作（命令、工作流）；本会话被请求取消时立即返回空，工作在后台跑到自身超时为止。
     * 工作线程上带着当前工具上下文。
     *
     * @param work 阻塞工作（不返回 null）
     * @param <T> 结果类型
     * @return 结果；已取消为空
     */
    public static <T> Optional<T> awaitUnlessCancelled(java.util.function.Supplier<T> work) {
        Optional<DaToolContext> context = DaToolContextHolder.get();
        return com.openjiuwen.agents.reactrails.toolkit.CancellableCall.await(() -> {
            context.ifPresent(DaToolContextHolder::set);
            try {
                return work.get();
            } finally {
                DaToolContextHolder.clear();
            }
        }, DaToolContextRegistry::isCurrentCancelled, java.time.Duration.ofMillis(200));
    }

    /**
     * 当前建档数（观测与测试用）。
     *
     * @return 在册上下文数
     */
    public static int size() {
        return CONTEXTS.size();
    }
}

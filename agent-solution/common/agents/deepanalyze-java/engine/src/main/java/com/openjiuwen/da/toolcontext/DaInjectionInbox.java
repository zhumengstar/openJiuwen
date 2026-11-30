/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 任务执行期间追加的消息（/api/agents/inject），按会话暂存，由 {@link DaToolContextRail} 在下一次模型调用前写进
 * 请求与会话上下文。
 *
 * <p>不用 DeepAgent.steer：它把消息放进 core 任务循环的队列，权限确认续跑走恢复路径不读这个队列，而且每次执行完
 * agent 实例就销毁，追加的消息随之丢失。暂存在这里与实例生命周期无关，续跑的第一次模型调用就能拿到。</p>
 *
 * @since 0.1.3
 */
public final class DaInjectionInbox {
    private static final ConcurrentHashMap<String, Queue<String>> INBOX = new ConcurrentHashMap<>();

    private DaInjectionInbox() {
    }

    /**
     * 暂存一条追加消息。
     *
     * @param sessionId 会话 id
     * @param message 已加框的消息正文
     */
    public static void offer(String sessionId, String message) {
        INBOX.computeIfAbsent(sessionId, key -> new ConcurrentLinkedQueue<>()).add(message);
    }

    /**
     * 取出并清空某会话的追加消息。
     *
     * @param sessionId 会话 id
     * @return 按到达顺序的消息，没有时为空
     */
    public static List<String> drain(String sessionId) {
        Queue<String> queue = sessionId == null ? null : INBOX.get(sessionId);
        List<String> drained = new ArrayList<>();
        for (String message = queue == null ? null : queue.poll(); message != null; message = queue.poll()) {
            drained.add(message);
        }
        return drained;
    }

    /**
     * 是否有没送到的追加消息。
     *
     * @param sessionId 会话 id
     * @return 有为 true
     */
    public static boolean hasPending(String sessionId) {
        Queue<String> queue = sessionId == null ? null : INBOX.get(sessionId);
        return queue != null && !queue.isEmpty();
    }

    /**
     * 任务落终态（非待答）或取消时丢弃没送到的消息。
     *
     * @param sessionId 会话 id
     */
    public static void clear(String sessionId) {
        if (sessionId != null) {
            INBOX.remove(sessionId);
        }
    }
}

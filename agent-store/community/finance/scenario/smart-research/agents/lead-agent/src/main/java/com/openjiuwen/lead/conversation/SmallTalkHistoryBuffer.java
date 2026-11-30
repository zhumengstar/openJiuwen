/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.conversation;

import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 欢迎页闲聊历史缓冲（2026-09-17 修复闲聊上下文丢失）。
 * 
 * <p>背景：2026-09-16 意图路由改造（!548）定「欢迎页闲聊不落历史」——answer 分支不建会话
 * 不落库（前端临时气泡，刷新即无）。副作用：欢迎页连续闲聊时 {@code recentHistory} 恒 null
 * （会话不存在），IntentRouterAgent 每轮只见当前一条消息，多轮上下文完全丢失（用户实证）。
 * 
 * <p>修复：answer 分支把 user/assistant 一轮问答记入本缓冲（key=sessionId；前端欢迎页闲聊
 * 复用同一 tid——MainView smalltalkTidRef），下次路由/回答时作为会话历史的兜底合并送
 * IntentRouterAgent。「闲聊不建会话不落库」的拍板不变（会话列表干净、前端气泡刷新即无语义不变）。
 * 
 * <p>边界（接受）：lead 重启丢闲聊上下文（与前端刷新即无对齐）；多副本部署下各副本独立
 * （灰度单副本）；每会话上限 agent.smalltalk-history-limit 条（默认 50=25 轮，
 * 与 agent.conversation-history-limit 口径对齐），全局 LRU 上限防长跑内存泄漏。
 *
 * @since v1.0.0
 */
@Component
public class SmallTalkHistoryBuffer {
    /** 全局缓冲会话数上限（LRU 淘汰，防长跑内存泄漏）。 */
    private static final int MAX_SESSIONS = 500;

    /** 每会话保留条数（user+assistant 合计；默认 50=25 轮，env AGENT_SMALLTALK_HISTORY_LIMIT 覆盖）。 */
    private final int maxPerSession;

    /** accessOrder=true 使 get 也刷新访问序（LRU）。 */
    private final Map<String, Deque<Map<String, Object>>> buffers =
            Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Deque<Map<String, Object>>> eldest) {
                    return size() > MAX_SESSIONS;
                }
            });

    public SmallTalkHistoryBuffer(
            @org.springframework.beans.factory.annotation.Value(
                    "${agent.smalltalk-history-limit:50}") int maxPerSession) {
        this.maxPerSession = maxPerSession;
    }

    /**
     * 记录一轮问答（user + assistant；空消息跳过）。 
     *
     * @param sessionId 会话ID。
     * @param userMessage 用户消息。
     * @param assistantReply 助手回复。
     */
    public void appendRound(String sessionId, String userMessage, String assistantReply) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        Deque<Map<String, Object>> q = buffers.computeIfAbsent(sessionId, k -> new ArrayDeque<>());
        synchronized (q) {
            if (userMessage != null && !userMessage.isBlank()) {
                q.addLast(Map.of("role", "user", "content", userMessage));
            }
            if (assistantReply != null && !assistantReply.isBlank()) {
                q.addLast(Map.of("role", "assistant", "content", assistantReply));
            }
            while (q.size() > maxPerSession) {
                q.pollFirst();
            }
        }
    }

    /**
     * 该会话的闲聊历史（旧→新）；无记录返回空列表（调用方回落会话历史）。 
     *
     * @param sessionId 会话ID。
     * @return 返回历史的结果。
     */
    public List<Map<String, Object>> history(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        Deque<Map<String, Object>> q = buffers.get(sessionId);
        if (q == null || q.isEmpty()) {
            return List.of();
        }
        synchronized (q) {
            return new ArrayList<>(q);
        }
    }

    /**
     * 路由命中（跳转子智能体）后清闲聊缓冲——后续历史归 conversationService，防双源混串。 
     *
     * @param sessionId 会话ID。
     */
    public void clear(String sessionId) {
        if (sessionId != null) {
            buffers.remove(sessionId);
        }
    }
}

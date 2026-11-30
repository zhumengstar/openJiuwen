/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.model;

/**
 * 一轮 chat 的入参（移植 Python backend/app/agent/runtime.py 的 stream_chat 参数集）。
 *
 * <p>controller 已解析好 customerName（Python sessions.py 里由 _normalize_customer +
 * CUST_NAME||name||"?" 得到），runtime 不再重复查客户。</p>
 *
 * @param sessionId    会话 id（用作 agent 缓存 key 与 conversation_id）
 * @param customerId   会话绑定客户 id（CustomerConsistencyRail 防串户基准）
 * @param customerName 当前客户姓名（注入 system prompt）
 * @param message      本轮用户消息
 * @return result
 * @since 0.1.0
 */
public record ChatCommand(String sessionId, int customerId, String customerName, String message) {
}

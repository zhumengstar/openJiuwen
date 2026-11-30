/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.carryout;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.session.AgentSessionApi;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 在会话状态中维护有界的业务办理记录，供任务状态管理和结果追踪使用。
 *
 * @since 0.1.0
 */
public final class SessionLedger {
    /**
     * 会话持久化状态使用的字段键。
     */
    public static final String STATE_KEY = "__moa_service_ledger__";

    /**
     * 会话台账允许保存的最大条目数。
     */
    public static final int MAX_RECORDS = 200;

    private SessionLedger() {
    }

    /**
     * 记录任务执行开始，维护有界会话台账。
     *
     * @param session 当前请求所属会话
     * @param taskId 台账中的任务标识
     * @param card 能力候选定义
     * @param query 本次用户请求文本
     */
    public static void started(AgentSessionApi session, String taskId, CandidateCard card, String query) {
        List<Map<String, Object>> records = records(session);
        if (records.stream().anyMatch(item -> taskId.equals(item.get("taskId")))) {
            return;
        }
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("taskId", taskId);
        record.put("candidateId", card.id());
        record.put("name", card.name());
        record.put("adapter", card.adapter());
        record.put("query", query);
        record.put("status", "RUNNING");
        record.put("timestamp", System.currentTimeMillis());
        records.add(record);
        if (records.size() > MAX_RECORDS) {
            records.remove(0);
        }
        save(session, records);
    }

    /**
     * 记录任务终态并更新会话台账中的对应条目。
     *
     * @param session 当前请求所属会话
     * @param taskId 台账中的任务标识
     * @param status 本次执行状态
     */
    public static void finished(AgentSessionApi session, String taskId, String status) {
        List<Map<String, Object>> records = records(session);
        records.stream().filter(item -> taskId.equals(item.get("taskId")))
                .forEach(item -> item.put("status", status));
        save(session, records);
    }

    /**
     * 读取会话内的执行台账；不存在时返回空列表。
     *
     * @param session 当前请求所属会话
     * @return 读取会话内的执行台账；不存在时返回空列表
     */
    public static List<Map<String, Object>> records(AgentSessionApi session) {
        Object stored = session.getState(STATE_KEY);
        if (stored == null) {
            return new ArrayList<>();
        }
        if (!(stored instanceof String text)) {
            throw new IllegalStateException("持久化会话状态必须为 JSON 字符串");
        }
        try {
            return Json.MAPPER.readValue(text,
                    new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() { });
        } catch (java.io.IOException exception) {
            throw new IllegalStateException("服务会话状态损坏", exception);
        }
    }

    private static void save(AgentSessionApi session, List<Map<String, Object>> records) {
        session.updateState(Map.of(STATE_KEY, Json.write(records)));
    }
}

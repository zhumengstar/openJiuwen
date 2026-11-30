/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.multiagent;

import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Travel specialist {@link MemberAgent} of the demo — one instance per child role
 * ({@code flight-query} 机票查询 / {@code trip-change} 退改签), selected by id.
 *
 * <p>Behavior:</p>
 * <ul>
 *   <li>domain check first: a query hitting an {@code outOfScopeKeywords} blacklist of the
 *       <em>other</em> specialist produces a 14000 handoff frame targeting {@code travel-main}
 *       (no FINISH) — the control agent routes the main controller back in, which re-classifies
 *       the query (real-LLM mode: the classifier sees chat history and re-routes);</li>
 *   <li>in-domain queries run a real LLM turn (role description as system prompt, simulated
 *       data declared in the prompt) or a deterministic scripted phrase in degraded mode;</li>
 *   <li>the answer frame (code 1000) is followed by the FINISH frame (code 10000).</li>
 * </ul>
 *
 * <p>{@code getState/loadState} carry a handled-count demo state so member state round-trips
 * through {@code AgentGroupState}.</p>
 *
 * @since 0.1.1
 */
public final class TravelChildAgent implements MemberAgent {
    private final String id;
    private final String rolePrompt;
    private final List<String> outOfScopeKeywords;
    private int handledCount;

    /**
     * Create a specialist member.
     *
     * @param id                 member id ({@link TravelAgentIds#FLIGHT_QUERY_ID} or
     *                           {@link TravelAgentIds#TRIP_CHANGE_ID})
     * @param rolePrompt         system-role description (declares the simulated data domain)
     * @param outOfScopeKeywords query keywords that bounce back to the main controller
     * @since 0.1.1
     */
    public TravelChildAgent(String id, String rolePrompt, List<String> outOfScopeKeywords) {
        this.id = id;
        this.rolePrompt = rolePrompt;
        this.outOfScopeKeywords = outOfScopeKeywords == null ? List.of() : outOfScopeKeywords;
    }

    /**
     * id.
     *
     * @return the member id
     * @since 0.1.1
     */
    public String id() {
        return id;
    }

    @Override
    public Iterator<Object> astream(Map<String, Object> message, AgentGroupSession session) {
        handledCount++;
        String query = queryOf(message);
        if (isOutOfScope(query)) {
            // 域外：不发 FINISH，仅 14000 handoff 回主控制器重新识别
            return List.<Object>of(new StreamData(
                    StreamCode.CONTROLLER_AGENT_HANDOFF_MESSAGE.getValue(),
                    "success",
                    Map.of("target_agent", Map.of("id", TravelAgentIds.MAIN_ID)),
                    "")).iterator();
        }
        List<Object> frames = new ArrayList<>();
        frames.add(new StreamData(1000, "success", answer(query), ""));
        frames.add(new StreamData(
                StreamCode.CONTROLLER_FINISH_MESSAGE.getValue(), "finish", Map.of(), ""));
        return frames.iterator();
    }

    @Override
    public Object getState() {
        // demo state carrier: survives an interrupt and round-trips through AgentGroupState
        return handledCount;
    }

    @Override
    public void loadState(Object state) {
        handledCount = state instanceof Number number ? number.intValue() : 0;
    }

    private boolean isOutOfScope(String query) {
        if (query == null) {
            return false;
        }
        for (String keyword : outOfScopeKeywords) {
            if (query.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private String answer(String query) {
        if (LlmSupport.hasLlm()) {
            return LlmSupport.chat(rolePrompt, query);
        }
        // degraded: deterministic phrase per role (e2e assertions rely on the marker + role hint)
        String scripted = switch (id) {
            case TravelAgentIds.FLIGHT_QUERY_ID -> "机票查询：已为您找到北京-上海航班（模拟数据），早班 8:00 起，票价 ¥1200 起。";
            case TravelAgentIds.TRIP_CHANGE_ID -> "退改签：已受理您的行程变更（模拟规则），改签手续费 ¥200，退款到账约 3 个工作日。";
            default -> "收到您的需求（模拟数据）。";
        };
        return LlmSupport.DEGRADED_MARKER + " " + scripted + " 需求: " + query;
    }

    private static String queryOf(Map<String, Object> message) {
        Object inputs = message == null ? null : message.get("inputs");
        if (inputs instanceof Map<?, ?> map) {
            Object query = map.get("query");
            return query == null ? String.valueOf(map) : String.valueOf(query);
        }
        return String.valueOf(inputs);
    }
}

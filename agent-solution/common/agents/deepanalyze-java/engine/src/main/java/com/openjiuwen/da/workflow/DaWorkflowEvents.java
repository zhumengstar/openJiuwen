/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import com.openjiuwen.agents.orchestration.MemberActivity;
import com.openjiuwen.agents.orchestration.MemberEventGate;
import com.openjiuwen.da.compat.DaPushEvents;
import com.openjiuwen.da.compat.DaSessionEventTap;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 一次编排运行（workflow_run 或一个委托任务）给前端的进度事件。
 *
 * <p>形状照原版 DA：SSE 事件名 {@value #SSE_EVENT}，载荷 {@code {type, workflowId, ...}}，type 依次为
 * workflow_start（workflowId、sessionId、teamName、mode、goal、agentCount）、成员的 workflow_agent_start /
 * workflow_agent_tool_call / workflow_agent_tool_result / workflow_agent_chunk / workflow_agent_complete（字段见
 * {@link MemberActivity.Kind}）和 workflow_complete（status、totalDuration、resultCount）。写进会话当前任务的 SSE
 * （{@link DaSessionEventTap}）；起止两件另照旧发到推送总线 "workflow:{workflowId}"。成员事件先经
 * {@link MemberEventGate} 限量限频，载荷里的文本已由 {@link MemberActivity} 截断。</p>
 *
 * <p>页面的工作流面板只认先见过 workflow_start、成员先见过 workflow_agent_start 的后续事件：写入的任务与上一次不同
 * （委托任务跑进了下一次回答）时，先补发这两类前导事件。</p>
 *
 * @since 0.1.3
 */
final class DaWorkflowEvents {
    /** SSE 事件名（原版 DA 的工作流事件统一以此名推送，页面按载荷 type 分派）。 */
    static final String SSE_EVENT = "workflow_event";

    private static final int GOAL_CHARS = 500;

    private final String sessionId;
    private final String workflowId;
    private final MemberActivity.Listener gate = new MemberEventGate(this::onMemberEvent);
    private final Map<String, Map<String, Object>> agentStarts = new LinkedHashMap<>();
    private Map<String, Object> startPayload;
    private String announcedTask;

    private DaWorkflowEvents(final String sessionId, final String workflowId) {
        this.sessionId = sessionId;
        this.workflowId = workflowId;
    }

    /**
     * 运行开始：发 workflow_start。
     *
     * @param sessionId 发起会话（空串：不写 SSE）
     * @param workflowId 运行 id
     * @param info 团队 / 图纸名、模式、运行目标与成员数
     * @return 本次运行的事件流
     */
    static DaWorkflowEvents start(final String sessionId, final String workflowId, final StartInfo info) {
        DaWorkflowEvents events = new DaWorkflowEvents(sessionId, workflowId);
        DaPushEvents.workflowStart(workflowId, info.teamName(), info.mode(), info.agentCount());
        Map<String, Object> payload = events.payload("workflow_start");
        payload.put("sessionId", sessionId);
        payload.put("teamName", info.teamName());
        payload.put("mode", info.mode());
        payload.put("goal", MemberActivity.clip(info.goal(), GOAL_CHARS));
        payload.put("agentCount", info.agentCount());
        events.emit(payload);
        return events;
    }

    /**
     * 成员活动的进度监听（已限流）。
     *
     * @return 监听器
     */
    MemberActivity.Listener listener() {
        return gate;
    }

    /**
     * 运行结束：发 workflow_complete。
     *
     * @param status completed / failed / cancelled
     * @param durationMs 总耗时（毫秒）
     * @param resultCount 结果数
     */
    void complete(final String status, final long durationMs, final int resultCount) {
        DaPushEvents.workflowComplete(workflowId, status, durationMs, resultCount);
        Map<String, Object> payload = payload("workflow_complete");
        payload.put("sessionId", sessionId);
        payload.put("status", status);
        payload.put("totalDuration", durationMs);
        payload.put("resultCount", resultCount);
        emit(payload);
    }

    private void onMemberEvent(final MemberActivity activity, final MemberActivity.Kind kind,
            final Map<String, Object> data) {
        Map<String, Object> payload = payload("workflow_agent_" + kind.name().toLowerCase(Locale.ROOT));
        payload.putAll(data);
        emit(payload);
    }

    private Map<String, Object> payload(final String type) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", type);
        payload.put("workflowId", workflowId);
        return payload;
    }

    private synchronized void emit(final Map<String, Object> payload) {
        Object type = payload.get("type");
        if ("workflow_start".equals(type)) {
            startPayload = payload;
        }
        if ("workflow_agent_start".equals(type)) {
            agentStarts.put(String.valueOf(payload.get("agentId")), payload);
        }
        DaSessionEventTap.push(sessionId, SSE_EVENT, taskId -> {
            List<Object> events = new ArrayList<>();
            if (!taskId.equals(announcedTask) && startPayload != null && startPayload != payload) {
                events.add(startPayload);
                agentStarts.values().stream().filter(start -> start != payload).forEach(events::add);
            }
            events.add(payload);
            announcedTask = taskId;
            return events;
        });
    }

    /**
     * 运行开始时的说明（workflow_start 的载荷字段）。
     *
     * @param teamName 团队 / 图纸名
     * @param mode 模式（pipeline / graph / council / parallel / single）
     * @param goal 运行目标
     * @param agentCount 成员数
     */
    record StartInfo(String teamName, String mode, String goal, int agentCount) {
    }
}

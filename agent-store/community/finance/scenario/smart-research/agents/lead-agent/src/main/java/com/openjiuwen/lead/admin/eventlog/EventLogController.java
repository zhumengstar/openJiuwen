/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.eventlog;

import com.openjiuwen.framework.eventlog.EventLog;
import com.openjiuwen.framework.eventlog.EventLogRecorder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 统一事件日志读回端点（SDK能力清单 §四 可解释性底座）。
 * 
 * <p>event_log 是<b>常驻基础设施</b>（不占能力勾选位，任何原子能力开启即记），因此本端点
 * <b>不做 capabilities 勾选门控</b>——与 RatingController（ratingEnabled 手解门控）、
 * CitationController（traceability 门控）不同；agentId 仅作必填归属校验
 * （防无主查询返回一整个会话的审计数据，口径同 RatingController 的 required）。
 * 
 * <p>{@code enabled} 语义=存储已配置（lead 进程导出 REPORT_DB_* 或旧名 EDD_DB_*），非能力开关；
 * 未配置 → enabled:false + 空事件表，不 500（fire-and-forget 落库同因）。
 * 
 * <p>消费方：用户端可解释性卡（QA_CHAPTER_GATE/QA_REPORT_GATE/ARBITRATION_CONFLICT 事件流）、
 * 后续仲裁读回（ArbitrationController 读同表 ARBITRATION_CONFLICT 类型）。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/event-log")
public class EventLogController {
    /**
     * 取某会话的事件日志（可按类型过滤）。
     *
     * @param sessionId 会话 id（前端 thread.id = lead conversationId）
     * @param agentId   智能体 id（必填，归属校验）
     * @param type      事件类型过滤（可选；空=全部。取值见 {@link EventLog} TYPE_* 常量）
     * @return {sessionId, agentId, enabled(存储已配置), total, counts(type→n), events(时间序)}
     */
    @GetMapping("/sessions/{sessionId}")
    public Map<String, Object> session(
            @PathVariable String sessionId,
            @RequestParam String agentId,
            @RequestParam(required = false) String type) {
        if (agentId == null || agentId.isBlank()) {
            return Map.of("error", "agentId 必填");
        }
        boolean isStorageConfigured = EventLogRecorder.isConfigured();
        List<EventLog> events = isStorageConfigured
                ? EventLogRecorder.readBySessionAndType(sessionId, type)
                : List.of();
        Map<String, Integer> counts = isStorageConfigured
                ? EventLogRecorder.countBySession(sessionId)
                : Map.of();
        return Map.of(
                "sessionId", sessionId,
                "agentId", agentId,
                // enabled=存储已配置（REPORT_DB_* 或旧名 EDD_DB_*），非能力勾选开关（事件日志常驻基础设施）
                "enabled", isStorageConfigured,
                "total", events.size(),
                "counts", counts,
                "events", events
        );
    }
}

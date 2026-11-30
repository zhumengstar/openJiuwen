/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

import com.moaagent.agent.support.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 只读取已完成任务的原生响应元数据，不从业务正文推断服务建议。
 *
 * @since 0.1.0
 */
public class DefaultServiceLeadOutResolver implements ServiceLeadOutResolver {
    @Override
    public Optional<ServiceLeadOut> resolve(ServiceLeadOutContext context) {
        List<ServiceLeadOutItem> suggestions = new ArrayList<>();
        String source = "L2";
        for (CompletedTask task : context.completedTasks()) {
            Map<String, Object> payload = Json.object(task.responseMetadata().get(ServiceLeadOutMetadata.KEY));
            if (!payload.isEmpty()) {
                if (suggestions.isEmpty()) {
                    source = text(payload, "source", "L2");
                }
                suggestions.addAll(items(payload.get("items"), task.taskId()));
            }
        }
        if (suggestions.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new ServiceLeadOut(ServiceLeadOut.SCHEMA, source,
                new ServiceLeadOutTrigger(context.taskId(), context.capabilityId(), context.capabilityName()),
                suggestions));
    }

    private static List<ServiceLeadOutItem> items(Object value, String sourceTask) {
        if (!(value instanceof List<?> values)) {
            return List.of();
        }
        List<ServiceLeadOutItem> result = new ArrayList<>();
        for (Object item : values) {
            Map<String, Object> fields = Json.object(item);
            String id = text(fields, "capabilityId", text(fields, "capability_id", ""));
            if (id.isBlank()) {
                continue;
            }
            result.add(new ServiceLeadOutItem(id,
                    text(fields, "title", text(fields, "name", "")),
                    text(fields, "hint", ""),
                    text(fields, "interaction", "BUTTON"),
                    text(fields, "risk", "LOW"), text(fields, "declineResponse", ""), sourceTask));
        }
        return List.copyOf(result);
    }

    private static String text(Map<String, Object> value, String key, String fallback) {
        Object result = value.get(key);
        return result == null ? fallback : String.valueOf(result);
    }
}

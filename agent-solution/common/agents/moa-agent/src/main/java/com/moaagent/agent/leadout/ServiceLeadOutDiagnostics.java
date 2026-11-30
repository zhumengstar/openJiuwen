/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

import com.moaagent.agent.support.Json;
import com.moaagent.agent.support.LogFields;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Summarizes lead-out field presence without logging replies, tokens, or request metadata.
 *
 * @since 0.1.0
 */
public final class ServiceLeadOutDiagnostics {
    private ServiceLeadOutDiagnostics() { }

    /**
     * Accepts either an items payload or a follow-up offers snapshot.
     *
     * @param payload lead-out payload
     * @return bounded field-presence diagnostics
     */
    public static Map<String, Object> summary(Object payload) {
        Map<String, Object> fields = Json.object(payload);
        Object raw = fields.containsKey("offers") ? fields.get("offers") : fields.get("items");
        List<?> items = raw instanceof List<?> values ? values : List.of();
        int replies = 0;
        int missing = 0;
        int invalid = 0;
        for (Object item : items) {
            Map<String, Object> value = Json.object(item);
            Object reply = value.get("declineResponse");
            if (!value.containsKey("declineResponse")) {
                missing++;
                continue;
            }
            if (!(reply instanceof String text) || text.length() > 2048) {
                invalid++;
                continue;
            }
            if (!text.isBlank()) {
                replies++;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("itemCount", items.size());
        result.put("declineResponseCount", replies);
        result.put("declineFieldsMissing", missing);
        result.put("declineFieldsInvalid", invalid);
        result.put("items", items.stream().limit(16).map(item -> {
            Map<String, Object> value = Json.object(item);
            Object reply = value.get("declineResponse");
            Object id = value.get("capabilityId");
            return Map.of("capabilityId", LogFields.text(id instanceof String text ? text : null),
                    "declineChars", reply instanceof String text ? text.length() : -1);
        }).toList());
        return result;
    }
}

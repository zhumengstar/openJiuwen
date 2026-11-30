/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout.skill;

import com.moaagent.agent.leadout.ServiceLeadOutContext;
import com.moaagent.agent.leadout.ServiceLeadOutContextContributor;
import com.moaagent.agent.support.Json;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * LeadOutModelContext
 *
 * @since 2026-10-06
 */
public final class LeadOutModelContext {
    private final List<String> metadataKeys;
    private final List<String> resultFields;
    private final ServiceLeadOutContextContributor contributor;
    private final int maxCharacters;
    private final com.moaagent.agent.leadout.ServiceLeadOutPolicy.Options policy;
    private final ServiceLeadOutInputProvider inputProvider;

    public LeadOutModelContext(ServiceLeadOutInputProvider inputProvider, int maxCharacters) {
        this.metadataKeys = List.of();
        this.resultFields = List.of();
        this.contributor = null;
        this.policy = com.moaagent.agent.leadout.ServiceLeadOutPolicy.Options.DEFAULT;
        this.inputProvider = java.util.Objects.requireNonNull(inputProvider);
        this.maxCharacters = maxCharacters;
    }

    public LeadOutModelContext(List<String> metadataKeys, List<String> resultFields,
            ServiceLeadOutContextContributor contributor, int maxCharacters) {
        this(metadataKeys, resultFields, contributor, maxCharacters,
                com.moaagent.agent.leadout.ServiceLeadOutPolicy.Options.DEFAULT);
    }

    public LeadOutModelContext(List<String> metadataKeys, List<String> resultFields,
            ServiceLeadOutContextContributor contributor, int maxCharacters,
            com.moaagent.agent.leadout.ServiceLeadOutPolicy.Options policy) {
        this.metadataKeys = List.copyOf(metadataKeys);
        this.resultFields = List.copyOf(resultFields);
        this.contributor = java.util.Objects.requireNonNull(contributor);
        this.maxCharacters = maxCharacters;
        this.policy = java.util.Objects.requireNonNull(policy);
        this.inputProvider = null;
    }

    /**
     * project
     *
     * @param context context
     * @return String
     */
    public String project(ServiceLeadOutContext context) {
        if (inputProvider != null) {
            return bounded(inputProvider.input(context));
        }
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("query", context.currentQuery());
        input.put("completed", context.completedTasks().stream().map(task -> Map.of(
                "capabilityId", task.capabilityId(), "name", task.capabilityName(), "status", task.status(),
                "facts", select(Json.object(task.result()), resultFields))).toList());
        input.put("planned", context.plannedCapabilityIds());
        input.put("available", context.availableCapabilities().stream()
                .filter(card -> com.moaagent.agent.leadout.ServiceLeadOutPolicy.available(card, policy))
                .map(card -> Map.of("id", card.id(), "name", card.name(), "description", card.description())).toList());
        input.put("metadata", select(context.requestMetadata(), metadataKeys));
        input.put("businessContext", contributor.contribute(context));
        return bounded(input);
    }

    private String bounded(Map<String, Object> input) {
        String json = Json.write(java.util.Objects.requireNonNull(input, "lead-out input"));
        if (json.length() > maxCharacters) {
            throw new IllegalArgumentException("服务带出模型上下文超过预算");
        }
        return json;
    }

    private static Map<String, Object> select(Map<String, Object> source, List<String> paths) {
        Map<String, Object> selected = new LinkedHashMap<>();
        for (String path : paths) {
            Object value = source;
            for (String segment : path.split("\\.")) {
                value = value instanceof Map<?, ?> fields ? fields.get(segment) : null;
            }
            if (value != null) {
                selected.put(path, value);
            }
        }
        return selected;
    }
}

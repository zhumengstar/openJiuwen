/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

import java.util.List;
import java.util.Optional;

/**
 * RuleServiceLeadOutResolver
 *
 * @since 2026-10-06
 */
public final class RuleServiceLeadOutResolver implements ServiceLeadOutResolver {
    private final List<Rule> rules;

    public RuleServiceLeadOutResolver(List<Rule> rules) {
        this.rules = List.copyOf(rules);
    }

    @Override
    public Optional<ServiceLeadOut> resolve(ServiceLeadOutContext context) {
        var items = rules.stream().filter(rule -> context.completedTasks().stream()
                .anyMatch(task -> rule.completedCapabilityId().equals(task.capabilityId())))
                .flatMap(rule -> rule.items().stream()).toList();
        return items.isEmpty() ? Optional.empty()
                : Optional.of(new ServiceLeadOut(ServiceLeadOut.SCHEMA, "BUSINESS", null, items));
    }

    public record Rule(String completedCapabilityId, List<ServiceLeadOutItem> items) {
        public Rule {
            if (completedCapabilityId == null || completedCapabilityId.isBlank()) {
                throw new IllegalArgumentException("带出规则必须声明已完成能力 ID");
            }
            items = items == null ? List.of() : List.copyOf(items);
        }
    }
}

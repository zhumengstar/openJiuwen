/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

import com.moaagent.agent.discovery.CandidateCard;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * ServiceLeadOutPolicy
 *
 * @since 2026-10-06
 */
public final class ServiceLeadOutPolicy {
    private ServiceLeadOutPolicy() { }

    public record Options(List<String> highRiskCapabilityIds, List<String> repeatableCapabilityIds,
            List<String> externalCapabilityIds) {
        /**
         * DEFAULT
         */
        public static final Options DEFAULT = new Options(List.of(), List.of(), List.of());

        public Options(List<String> highRiskCapabilityIds, List<String> repeatableCapabilityIds) {
            this(highRiskCapabilityIds, repeatableCapabilityIds, List.of());
        }

        public Options {
            highRiskCapabilityIds = highRiskCapabilityIds == null ? List.of() : List.copyOf(highRiskCapabilityIds);
            repeatableCapabilityIds = repeatableCapabilityIds == null ? List.of() : List
                    .copyOf(repeatableCapabilityIds);
            externalCapabilityIds = externalCapabilityIds == null ? List.of() : List.copyOf(externalCapabilityIds);
        }
    }

    /**
     * available
     *
     * @param card card
     * @param options options
     * @return boolean
     */
    public static boolean available(CandidateCard card, Options options) {
        return card.kind() != CandidateCard.Kind.TOOL && (card.risk() == CandidateCard.Risk.LOW
                || options.highRiskCapabilityIds().contains(card.id()));
    }

    /**
     * filter
     *
     * @param result result
     * @param context context
     * @return ServiceLeadOut
     */
    public static ServiceLeadOut filter(ServiceLeadOut result, ServiceLeadOutContext context) {
        return filter(result, context, Options.DEFAULT);
    }

    /**
     * filter
     *
     * @param result result
     * @param context context
     * @param options options
     * @return ServiceLeadOut
     */
    public static ServiceLeadOut filter(ServiceLeadOut result, ServiceLeadOutContext context, Options options) {
        Set<String> excluded = new LinkedHashSet<>(context.plannedCapabilityIds());
        context.completedTasks().forEach(task -> excluded.add(task.capabilityId()));
        excluded.removeAll(options.repeatableCapabilityIds());
        List<ServiceLeadOutItem> items = result == null ? List.of() : result.items().stream()
                .filter(item -> item != null && !excluded.contains(item.capabilityId()))
                .flatMap(item -> {
                    var local = context.availableCapabilities().stream()
                        .filter(card -> card.id().equals(item.capabilityId()))
                        .filter(card -> available(card, options))
                        .map(card -> new ServiceLeadOutItem(card.id(), card.name(), item.hint(),
                                "TEXT".equals(item.interaction()) ? "TEXT" : "BUTTON", card.risk().name(),
                                        item.declineResponse(), item.sourceTask()));
                    if (context.availableCapabilities().stream().anyMatch(card -> card.id().equals(item
                            .capabilityId()))) {
                        return local;
                    }
                    // Metadata publishers may defer explicitly authorized foreign targets to the caller's catalog.
                    return "L2".equals(context.agentRole())
                            && options.externalCapabilityIds().contains(item.capabilityId())
                            ? java.util.stream.Stream.of(new ServiceLeadOutItem(item.capabilityId(), "", item.hint(),
                                    "TEXT".equals(item.interaction()) ? "TEXT" : "BUTTON", "LOW",
                                            item.declineResponse(), item.sourceTask()))
                            : java.util.stream.Stream.empty();
                })
                .filter(item -> excluded.add(item.capabilityId())).limit(2).toList();
        return new ServiceLeadOut(ServiceLeadOut.SCHEMA, result == null ? "BUSINESS" : result.source(),
                new ServiceLeadOutTrigger(context.taskId(), context.capabilityId(), context.capabilityName()), items);
    }
}

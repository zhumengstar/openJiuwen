/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.leadout;

import com.moaagent.agent.leadout.RuleServiceLeadOutResolver;
import com.moaagent.agent.leadout.ServiceLeadOutCoordinator;

import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

@ConfigurationProperties("moa.service-lead-out")
public record ServiceLeadOutProperties(@DefaultValue("false") boolean skillEnabled, String root, String entry,
        @DefaultValue("lead-out-agent") String agentId, @DefaultValue("lead-out-workspace") String workspace,
        @DefaultValue("6") int maxIterations, @DefaultValue("8s") Duration timeout,
        @DefaultValue("2") int concurrency, @DefaultValue("64000") int maxInputCharacters,
        List<String> metadataKeys, List<String> resultFields, List<RuleServiceLeadOutResolver.Rule> rules,
        String rulesResource, @DefaultValue("FRONTEND") ServiceLeadOutCoordinator.Delivery delivery,
        List<String> highRiskCapabilityIds, List<String> repeatableCapabilityIds,
        List<String> externalCapabilityIds) {
    public ServiceLeadOutProperties {
        metadataKeys = metadataKeys == null ? List.of() : List.copyOf(metadataKeys);
        resultFields = resultFields == null ? List.of() : List.copyOf(resultFields);
        rules = rules == null ? List.of() : List.copyOf(rules);
        highRiskCapabilityIds = highRiskCapabilityIds == null ? List.of() : List.copyOf(highRiskCapabilityIds);
        repeatableCapabilityIds = repeatableCapabilityIds == null ? List.of() : List.copyOf(repeatableCapabilityIds);
        externalCapabilityIds = externalCapabilityIds == null ? List.of() : List.copyOf(externalCapabilityIds);
        if (maxInputCharacters < 1024 || maxInputCharacters > 256000) {
            throw new IllegalArgumentException("服务带出上下文预算必须在 1024 到 256000 字符之间");
        }
    }

    /**
     * policy
     *
     * @return com.moaagent.agent.leadout.ServiceLeadOutPolicy.Options
     */
    public com.moaagent.agent.leadout.ServiceLeadOutPolicy.Options policy() {
        return new com.moaagent.agent.leadout.ServiceLeadOutPolicy.Options(
                highRiskCapabilityIds, repeatableCapabilityIds, externalCapabilityIds);
    }
}

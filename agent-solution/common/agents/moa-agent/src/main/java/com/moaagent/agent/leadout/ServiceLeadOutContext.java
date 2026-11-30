/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

import com.moaagent.agent.discovery.CandidateCard;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Collections;

/**
 * 服务带出 Resolver 的只读输入。上下文在调用 Resolver 前构造完成，避免异步处理期间读取变化中的会话对象。
 *
 * @param conversationId 会话标识
 * @param currentQuery 本轮用户请求
 * @param taskId 触发任务标识
 * @param taskDisplayName 触发任务展示名称
 * @param capabilityId 触发能力标识
 * @param capabilityName 触发能力名称
 * @param normalizedExecutionResult 规范化执行结果
 * @param completedTasks 已完成任务摘要
 * @param plannedCapabilityIds 本次规划中已经绑定的能力标识
 * @param availableCapabilities 当前候选能力目录
 * @param requestMetadata 当前请求的只读 metadata 投影
 * @param domain 业务域，未定义时为空
 * @param agentRole 当前智能体角色
 * @since 0.1.0
 */
public record ServiceLeadOutContext(String conversationId, String currentQuery, String taskId,
        String taskDisplayName, String capabilityId, String capabilityName, String normalizedExecutionResult,
        List<CompletedTask> completedTasks, List<String> plannedCapabilityIds,
        List<CandidateCard> availableCapabilities,
        Map<String, Object> requestMetadata, String domain, String agentRole,
        Map<String, Object> completionFacts) {
    public ServiceLeadOutContext(String conversationId, String currentQuery, String taskId,
            String taskDisplayName, String capabilityId, String capabilityName, String normalizedExecutionResult,
            List<CompletedTask> completedTasks, List<String> plannedCapabilityIds,
            List<CandidateCard> availableCapabilities, Map<String, Object> requestMetadata,
            String domain, String agentRole) {
        this(conversationId, currentQuery, taskId, taskDisplayName, capabilityId, capabilityName,
                normalizedExecutionResult, completedTasks, plannedCapabilityIds, availableCapabilities,
                requestMetadata, domain, agentRole, Map.of());
    }

    public ServiceLeadOutContext {
        completedTasks = completedTasks == null ? List.of() : List.copyOf(completedTasks);
        plannedCapabilityIds = plannedCapabilityIds == null ? List.of() : List.copyOf(plannedCapabilityIds);
        availableCapabilities = availableCapabilities == null ? List.of() : List.copyOf(availableCapabilities);
        // Map.copyOf rejects null values. Metadata is supplied by the runtime and may
        // legitimately contain a nullable optional field, so keep the values while
        // exposing an immutable snapshot to business resolvers.
        requestMetadata = requestMetadata == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(requestMetadata));
        completionFacts = completionFacts == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(completionFacts));
        currentQuery = currentQuery == null ? "" : currentQuery;
        normalizedExecutionResult = normalizedExecutionResult == null ? "" : normalizedExecutionResult;
        domain = domain == null ? "" : domain;
        agentRole = agentRole == null ? "" : agentRole;
    }
}

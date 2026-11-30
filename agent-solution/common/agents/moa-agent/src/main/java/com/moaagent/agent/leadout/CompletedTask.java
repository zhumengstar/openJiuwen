/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

/**
 * 已完成任务的最小结构化摘要，供服务带出解析使用。
 *
 * @param taskId 任务标识
 * @param displayName 任务展示名称
 * @param capabilityId 能力标识
 * @param capabilityName 能力名称
 * @param status 任务状态
 * @param result 规范化后的执行结果
 * @since 0.1.0
 */
public record CompletedTask(String taskId, String displayName, String capabilityId, String capabilityName,
        String status, String result, java.util.Map<String, Object> responseMetadata) {
    public CompletedTask {
        responseMetadata = ServiceLeadOutMetadata.project(responseMetadata);
    }
}

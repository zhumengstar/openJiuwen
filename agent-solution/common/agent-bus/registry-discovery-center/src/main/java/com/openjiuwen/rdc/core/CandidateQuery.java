/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

/**
 * D1 candidate query (FEAT-048 L2 §2.1): live instances of one agent within
 * the caller tenant. The region filter is advisory — backends that cannot
 * push it down may apply it in memory.
 *
 * @param tenantId caller tenant
 * @param agentId target agent identifier
 * @param contractVersion optional contract version filter, null = no filter
 * @param region optional region filter, null or blank = no filter
 * @since 0.1.0 (2026)
 */
public record CandidateQuery(String tenantId, String agentId, String contractVersion, String region) {
    // 仅规范构造器，无额外成员。
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

/**
 * D2 card read reference (FEAT-048 L2 §2.1). The version parameter is the
 * business/capability version hint reserved by the contract; the current
 * delivery always serves the latest snapshot.
 *
 * @param tenantId caller tenant
 * @param agentId target agent identifier
 * @param version optional business/capability version hint, null = latest
 * @since 0.1.0 (2026)
 */
public record TenantCardRef(String tenantId, String agentId, String version) {
    // 仅规范构造器，无额外成员。
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

/**
 * Locator of one registered instance for A2 heartbeat and A3 deregister
 * (FEAT-048 L2 §2.1). The tenant comes from the X-Tenant-ID header, never
 * from the URL or body.
 *
 * @param tenantId caller tenant
 * @param agentId registered agent identifier
 * @param instanceId derived stable instance identifier
 * @since 0.1.0 (2026)
 */
public record TenantAgentInstanceRef(String tenantId, String agentId, String instanceId) {
    // 仅规范构造器，无额外成员。
}

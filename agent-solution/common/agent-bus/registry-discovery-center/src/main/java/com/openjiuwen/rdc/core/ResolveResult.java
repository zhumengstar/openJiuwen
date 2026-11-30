/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

/**
 * D4 route-handle resolution answer (FEAT-048 L2 §2.1): the routing-fact
 * address is visible only through this interface — the candidate surface
 * never carries it.
 *
 * @param instanceId the resolved instance identifier
 * @param endpointUrl the resolved physical JSON-RPC endpoint
 * @param routeKey the server-side route key
 * @param contractVersion the instance contract version
 * @param capabilityVersion the instance capability version
 * @since 0.1.0 (2026)
 */
public record ResolveResult(String instanceId, String endpointUrl, String routeKey, String contractVersion,
        String capabilityVersion) {
    // 仅规范构造器，无额外成员。
}

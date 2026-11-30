/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.api.v2;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A1 request body (FEAT-048 L2 §5.1): field names are the unified wire
 * contract the ext registration client serializes with Gson — do not rename
 * components. {@code tenantId} is not part of the body (it comes from the
 * {@code X-Tenant-ID} header); unknown fields are ignored for forward
 * compatibility.
 *
 * @param address routing-fact address injected by the deployment plane
 * @param port real listening port of the instance
 * @param endpointPath JSON-RPC endpoint path the instance serves (optional)
 * @param serviceId logical service identifier (optional, default agentId)
 * @param weight routing weight (optional, default 100)
 * @param maxConcurrency per-instance concurrency ceiling (optional, default 10)
 * @param region deployment region (optional)
 * @param frameworkType framework identifier (optional, default JIUWEN)
 * @param contractVersion contract version (optional, default 1.0.0)
 * @param capabilityVersion capability version (optional, default 1.0.0)
 * @param agentCardJson the agent card JSON (name must equal agentId)
 * @since 0.1.0 (2026)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RegistrationRequestBody(String address, Integer port, String endpointPath, String serviceId,
        Integer weight, Integer maxConcurrency, String region, String frameworkType, String contractVersion,
        String capabilityVersion, String agentCardJson) {
}

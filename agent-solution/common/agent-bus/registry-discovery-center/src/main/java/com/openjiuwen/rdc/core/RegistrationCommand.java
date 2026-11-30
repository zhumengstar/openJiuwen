/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

/**
 * A1 registration command handed to {@link RegistryBackend} implementations
 * (FEAT-048 L2 §5.1). The facade has already applied the server-side
 * defaults (serviceId=agentId, weight=100, maxConcurrency=10,
 * endpointPath=/a2a, contract/capability version 1.0.0, framework JIUWEN)
 * so backends receive concrete values; the instance identifier is derived
 * inside the backend from (tenantId, agentId, address, port).
 *
 * @param tenantId caller tenant from the X-Tenant-ID header
 * @param agentId registered agent identifier (card name must equal it)
 * @param address routing-fact address injected by the deployment plane
 * @param port real listening port of the instance
 * @param endpointPath JSON-RPC endpoint path the instance serves
 * @param serviceId logical service identifier (default agentId)
 * @param weight routing weight (default 100)
 * @param maxConcurrency per-instance concurrency ceiling (default 10)
 * @param region deployment region, or null when not applicable
 * @param frameworkType framework identifier, or null when not applicable
 * @param contractVersion contract version (default 1.0.0)
 * @param capabilityVersion capability version (default 1.0.0)
 * @param agentCardJson the submitted agent card JSON (name must equal agentId)
 * @since 0.1.0 (2026)
 */
public record RegistrationCommand(String tenantId, String agentId, String address, int port, String endpointPath,
        String serviceId, int weight, int maxConcurrency, String region, String frameworkType,
        String contractVersion, String capabilityVersion, String agentCardJson) {

    /**
     * Default JSON-RPC endpoint path applied when the caller omits it.
     */
    public static final String DEFAULT_ENDPOINT_PATH = "/a2a";

    /**
     * Default contract/capability version applied when the caller omits them.
     */
    public static final String DEFAULT_VERSION = "1.0.0";

    /**
     * Default routing weight applied when the caller omits it.
     */
    public static final int DEFAULT_WEIGHT = 100;

    /**
     * Default per-instance concurrency ceiling applied when the caller omits it.
     */
    public static final int DEFAULT_MAX_CONCURRENCY = 10;
}

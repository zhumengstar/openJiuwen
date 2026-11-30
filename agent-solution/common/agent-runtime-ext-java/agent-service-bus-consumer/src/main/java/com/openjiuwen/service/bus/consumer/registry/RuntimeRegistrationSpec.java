/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.registry;

/**
 * One registration fact set the runtime publishes to the RDC unified API v2
 * face (FEAT-048 v2 A1). The instance identifier is deliberately absent: the
 * RDC derives it server-side from {@code (tenantId, agentId, address, port)},
 * so the same registration key stays stable across restarts and repeated
 * registrations are idempotent upserts.
 *
 * @param tenantId        authoritative tenant scope of the registration
 * @param agentId         registered Agent identifier, equal to the service id
 * @param address         deployment-injected address (Pod IP / Service address)
 * @param port            real listening port
 * @param endpointPath    JSON-RPC endpoint path of this instance
 * @param contractVersion declared contract version
 * @param agentCardJson   complete Agent Card JSON, stored byte-faithfully
 * @since 2026-09-20
 */
public record RuntimeRegistrationSpec(String tenantId, String agentId, String address, int port,
        String endpointPath, String contractVersion, String agentCardJson) {
}

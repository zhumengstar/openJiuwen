/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.routing;

import java.util.Optional;

/**
 * Task owner index abstraction (FEAT-011 L2 §4.3, M1-1; decision D1=a). Binds
 * {@code (tenantId, taskId)} to the owning instance's route handle (+ target
 * service id) at create time, and routes resume / GetTask / SubscribeToTask
 * back to the original Task owner. NOT a registry query and NOT exposed to
 * the client.
 *
 * <p><b>Composite key (§8.1 #1).</b> The key is {@code (tenantId, taskId)},
 * NOT a bare {@code taskId}. A query from tenant-B for a task owned by
 * tenant-A misses (different key), so the binding is never returned to the
 * wrong tenant and the runtime is never called — cross-tenant isolation is
 * discharged at the Gateway layer (§8.1 #8), not delegated downstream.
 *
 * <p><b>Active renewal (§8 #4).</b> Owner-hit read paths call
 * {@link #touch(String, String)} after a successful resolve so the binding's
 * TTL slides with the last query ("命中续期 + 到期自然淘汰" retention).
 *
 * <p>In-process single-replica (D1=a); cross-replica sharing (Redis, FEAT-003)
 * is deliberately deferred — this interface is the reserved extension point.
 *
 * @since 0.2.0
 */
public interface OwnerIndex {
    /**
     * Bind a task to the owning instance's route handle and target service id
     * (create path, first taskId). Refreshes TTL on re-write. The target
     * service id lets the BUS query path route a query to the owner without
     * re-resolving by agentId (a GetTask body carries only {@code params.id},
     * no agentId).
     *
     * @param tenantId authoritative caller tenant (G2) — the Task owner tenant
     * @param taskId runtime task id
     * @param routeHandle opaque route handle of the owning instance
     * @param targetServiceId owning instance's target service id (BUS query routing)
     */
    void put(String tenantId, String taskId, String routeHandle, String targetServiceId);

    /**
     * Look up the owner binding for a task (resume / GetTask / SubscribeToTask
     * path, read-only). Returns empty if unknown, expired, OR the
     * {@code (tenantId, taskId)} pair does not match a binding — a cross-tenant
     * query for another tenant's task misses (§8.1 #1/#8).
     *
     * @param tenantId authoritative caller tenant (G2)
     * @param taskId runtime task id
     * @return the owner binding, or empty if unknown / expired / cross-tenant
     */
    Optional<OwnerBinding> find(String tenantId, String taskId);

    /**
     * Renew the binding's TTL for an owner-hit read path (§8 #4 active
     * renewal). A miss is a no-op — touch never creates a binding.
     *
     * @param tenantId authoritative caller tenant (G2)
     * @param taskId runtime task id
     */
    void touch(String tenantId, String taskId);

    /**
     * Clear all bindings (test / admin helper).
     */
    void clear();

    /**
     * Owning-instance binding for a task: the route handle used to resolve the
     * forward address, plus the target service id used by the BUS query path.
     *
     * @param routeHandle opaque route handle of the owning instance
     * @param targetServiceId owning instance's target service id (BUS query routing)
     */
    record OwnerBinding(String routeHandle, String targetServiceId) {
    }
}

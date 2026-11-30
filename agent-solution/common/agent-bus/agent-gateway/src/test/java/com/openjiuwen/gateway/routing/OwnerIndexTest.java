/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link InMemoryOwnerIndex}, incl. the {@code (tenantId, taskId)}
 * composite key (FEAT-011 §8.1 #1/#8), the {@link OwnerIndex#touch} active
 * renewal (§8 #4), and the owner binding used by the BUS query path to route a
 * query to the task's owning runtime (route handle + target service id).
 *
 * <p>Reproduction: {@code mvn -o test -Dtest=OwnerIndexTest} (agent-gateway module).
 *
 * @since 0.2.0
 */
class OwnerIndexTest {
    private final InMemoryOwnerIndex ownerIndex = new InMemoryOwnerIndex(3_600_000L, 0L); // no sweeper

    @Test
    void findReturnsRouteHandleAndTargetServiceId() {
        ownerIndex.put("tenant-1", "task-1", "handle-1", "svc-owner-1");
        var binding = ownerIndex.find("tenant-1", "task-1");
        assertThat(binding).isPresent();
        assertThat(binding.get().routeHandle()).isEqualTo("handle-1");
        assertThat(binding.get().targetServiceId()).isEqualTo("svc-owner-1");
    }

    @Test
    void findMissesForUnknownTask() {
        assertThat(ownerIndex.find("tenant-1", "ghost")).isEmpty();
    }

    /**
     * §8.1 #1/#8: a query from tenant-B for a task owned by tenant-A MUST miss (composite key) —
     * the binding is never returned to the wrong tenant, so the runtime is never called and no
     * cross-tenant snapshot/stream leaks.
     */
    @Test
    void findMissesForCrossTenantTask() {
        ownerIndex.put("tenant-A", "task-x", "h-A", "svc-A");
        // same taskId, different tenant → miss (different composite key)
        assertThat(ownerIndex.find("tenant-B", "task-x")).isEmpty();
        // the owning tenant still resolves its own binding
        assertThat(ownerIndex.find("tenant-A", "task-x").map(OwnerIndex.OwnerBinding::routeHandle))
                .contains("h-A");
    }

    /**
     * §8.1 #1: same taskId across two tenants does NOT collide — each tenant's task is a distinct
     * composite-key entry (a bare-taskId map would overwrite, leaking/corrupting the binding).
     */
    @Test
    void sameTaskIdAcrossTenantsDoesNotCollide() {
        ownerIndex.put("tenant-A", "shared-id", "h-A", "svc-A");
        ownerIndex.put("tenant-B", "shared-id", "h-B", "svc-B");
        assertThat(ownerIndex.find("tenant-A", "shared-id").map(OwnerIndex.OwnerBinding::routeHandle))
                .contains("h-A");
        assertThat(ownerIndex.find("tenant-B", "shared-id").map(OwnerIndex.OwnerBinding::routeHandle))
                .contains("h-B");
    }

    /**
     * §8 #4 active renewal: touch slides the TTL from the moment of the hit, so a
     * binding kept alive by periodic queries outlives the base TTL since its write.
     *
     * @throws InterruptedException if the TTL wait sleeps are interrupted
     */
    @Test
    void touchRenewsTtlOnOwnerHit() throws InterruptedException {
        InMemoryOwnerIndex sliding = new InMemoryOwnerIndex(400L, 0L);
        sliding.put("tenant-1", "task-9", "h-9", "svc-9");
        Thread.sleep(200L);
        sliding.touch("tenant-1", "task-9");
        Thread.sleep(200L);
        // t=400ms: the ORIGINAL TTL would have expired the entry; the touch at
        // t=200ms re-anchored expiry to 600ms — still present.
        assertThat(sliding.find("tenant-1", "task-9")).isPresent();
        Thread.sleep(450L);
        // t=850ms > 600ms (last touch + TTL): naturally evicted on read.
        assertThat(sliding.find("tenant-1", "task-9")).isEmpty();
    }

    /**
     * touch never creates a binding — a miss stays a miss (renewal is
     * hit-path-only, L2 §4.3).
     */
    @Test
    void touchOnMissIsNoOp() {
        ownerIndex.touch("tenant-1", "ghost");
        assertThat(ownerIndex.find("tenant-1", "ghost")).isEmpty();
    }
}

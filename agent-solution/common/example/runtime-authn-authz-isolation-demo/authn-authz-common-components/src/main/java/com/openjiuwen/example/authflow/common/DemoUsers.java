/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.authflow.common;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Demo user directory user1..user10, the stand-in for an institutional IAM store.
 *
 * <p>Identity (who) travels on the token and the runtime headers; roles (what may be done)
 * are resolved here by subject at decision time, mirroring the L2 design's rule that the
 * context carries identity only, never role sets.</p>
 *
 * @since 2026-10-21
 */
public final class DemoUsers {
    /** Permission to delegate work to the remote agent through the agent-b tool. */
    public static final String ROLE_DELEGATE = "a2a:delegate";

    /** Permission to call the query_order tool. */
    public static final String ROLE_ORDER_READ = "order:read";

    /** Permission to call the delete_order tool. */
    public static final String ROLE_ORDER_DELETE = "order:delete";

    /** Tenant that agent-b serves. */
    public static final String TENANT_1 = "tenant-1";

    /** Tenant that agent-b must refuse (cross-tenant isolation scenario). */
    public static final String TENANT_2 = "tenant-2";

    private static final Map<String, DemoUser> USERS = buildUsers();

    private DemoUsers() {
    }

    private static Map<String, DemoUser> buildUsers() {
        Map<String, DemoUser> users = new LinkedHashMap<>();
        // Full chain success.
        users.put("user1", new DemoUser("user1", TENANT_1, "space-1",
                Set.of(ROLE_DELEGATE, ROLE_ORDER_READ, ROLE_ORDER_DELETE), false));
        users.put("user2", new DemoUser("user2", TENANT_1, "space-1",
                Set.of(ROLE_DELEGATE, ROLE_ORDER_READ, ROLE_ORDER_DELETE), false));
        // May delegate and read, denied at the delete_order tool on agent-b.
        users.put("user3", new DemoUser("user3", TENANT_1, "space-1",
                Set.of(ROLE_DELEGATE, ROLE_ORDER_READ), false));
        users.put("user4", new DemoUser("user4", TENANT_1, "space-1",
                Set.of(ROLE_DELEGATE, ROLE_ORDER_READ), false));
        // Cross-tenant callers, denied at agent-b's entry authorization.
        users.put("user5", new DemoUser("user5", TENANT_2, "space-2",
                Set.of(ROLE_DELEGATE, ROLE_ORDER_READ, ROLE_ORDER_DELETE), false));
        users.put("user6", new DemoUser("user6", TENANT_2, "space-2",
                Set.of(ROLE_DELEGATE, ROLE_ORDER_READ), false));
        // Holds tool roles but no delegation permission, denied on agent-a by DelegateGuardRail.
        users.put("user7", new DemoUser("user7", TENANT_1, "space-1",
                Set.of(ROLE_ORDER_READ, ROLE_ORDER_DELETE), false));
        // May delegate but holds no tool role, denied at every business tool on agent-b.
        users.put("user8", new DemoUser("user8", TENANT_1, "space-1",
                Set.of(ROLE_DELEGATE), false));
        users.put("user9", new DemoUser("user9", TENANT_1, "space-1",
                Set.of(ROLE_DELEGATE, ROLE_ORDER_READ, ROLE_ORDER_DELETE), false));
        // Token revoked: authentication itself fails with 401.
        users.put("user10", new DemoUser("user10", TENANT_1, "space-1",
                Set.of(ROLE_DELEGATE, ROLE_ORDER_READ), true));
        return users;
    }

    /**
     * Looks a user up by subject id.
     *
     * @param userId subject id from the verified token
     * @return the user; empty when the subject is unknown
     */
    public static Optional<DemoUser> of(String userId) {
        return userId == null ? Optional.empty() : Optional.ofNullable(USERS.get(userId));
    }

    /** One demo user. {@code revoked} simulates a token withdrawn before expiry. */
    public record DemoUser(String userId, String tenantId, String spaceId, Set<String> roles, boolean revoked) {
    }
}

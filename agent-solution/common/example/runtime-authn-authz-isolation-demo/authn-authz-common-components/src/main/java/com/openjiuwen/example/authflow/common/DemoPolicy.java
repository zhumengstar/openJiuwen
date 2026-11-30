/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.authflow.common;

import com.openjiuwen.service.spec.security.AuthorizationResult;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/**
 * The demo's policy decision point: a static table standing in for an institutional
 * IAM/PDP call. Roles are resolved from {@link DemoUsers} by subject at decision time.
 *
 * <p>Every decision fails closed: unknown subject, revoked subject or absent identity
 * is a deny.</p>
 *
 * @since 2026-10-21
 */
public final class DemoPolicy {
    private static final Logger LOGGER = LoggerFactory.getLogger(DemoPolicy.class);

    private DemoPolicy() {
    }

    /**
     * Ingress REST authorization, called through the runtime's
     * {@code FineGrainedAuthorizer} SPI on {@code @AuthorizedResource} endpoints.
     *
     * @param userId {@code X-User-ID} header value, may be null or anonymous
     * @param tenantId {@code X-Tenant-ID} header value, may be null
     * @param resource annotation resource, e.g. {@code a2a}
     * @param action annotation action, e.g. {@code rpc}
     * @param calleeSide true on agent-b (the delegated-to side), false on agent-a
     * @return policy verdict
     */
    public static Decision authorizeEntry(String userId, String tenantId, String resource, String action,
            boolean calleeSide) {
        LOGGER.info("[authflow] authorize {}/{} user={} tenant={}{}", resource, action, userId, tenantId,
                calleeSide ? " (agent-b)" : " (agent-a)");
        // Agent cards are public discovery metadata: agent-a's unauthenticated card fetch
        // must pass so the remote tool can be injected; the A2A RPC itself stays guarded.
        if ("agent-card".equals(resource) && "read".equals(action)) {
            return Decision.allow();
        }
        if (userId == null || userId.isBlank() || IdentityScope.Bound.ANONYMOUS_USER.equals(userId)) {
            return Decision.deny("authenticated identity required for " + resource + "/" + action);
        }
        if (calleeSide && DemoUsers.TENANT_2.equals(tenantId)) {
            return Decision.deny("tenant " + DemoUsers.TENANT_2 + " may not call agent-b (tenant isolation)");
        }
        return Decision.allow();
    }

    /**
     * Outbound delegation check on agent-a: may this subject use the remote agent-b tool?
     *
     * @param userId subject id
     * @return policy verdict
     */
    public static Decision checkDelegate(String userId) {
        if (userId == null || userId.isBlank() || IdentityScope.Bound.ANONYMOUS_USER.equals(userId)) {
            return Decision.deny("delegation requires an authenticated identity");
        }
        Optional<DemoUsers.DemoUser> user = DemoUsers.of(userId).filter(subject -> !subject.revoked());
        if (user.isEmpty()) {
            return Decision.deny("unknown or revoked subject " + userId);
        }
        if (!user.get().roles().contains(DemoUsers.ROLE_DELEGATE)) {
            return Decision.deny("subject " + userId + " lacks role " + DemoUsers.ROLE_DELEGATE);
        }
        return Decision.allow();
    }

    /**
     * Tool authorization on agent-b: may this subject call this business tool?
     *
     * @param userId subject id
     * @param toolName tool being called, e.g. {@code delete_order}
     * @return policy verdict
     */
    public static Decision checkTool(String userId, String toolName) {
        String requiredRole = requiredRole(toolName);
        if (requiredRole == null) {
            return Decision.deny("tool " + toolName + " is not policy-managed");
        }
        if (userId == null || userId.isBlank() || IdentityScope.Bound.ANONYMOUS_USER.equals(userId)) {
            return Decision.deny("tool " + toolName + " requires an authenticated identity");
        }
        Optional<DemoUsers.DemoUser> user = DemoUsers.of(userId).filter(subject -> !subject.revoked());
        if (user.isEmpty()) {
            return Decision.deny("unknown or revoked subject " + userId);
        }
        if (!user.get().roles().contains(requiredRole)) {
            return Decision.deny("tool " + toolName + " requires role " + requiredRole);
        }
        return Decision.allow();
    }

    private static String requiredRole(String toolName) {
        return switch (toolName == null ? "" : toolName) {
            case "query_order" -> DemoUsers.ROLE_ORDER_READ;
            case "delete_order" -> DemoUsers.ROLE_ORDER_DELETE;
            default -> null;
        };
    }

    /** One policy verdict. */
    public record Decision(boolean allowed, String reason) {
        static Decision allow() {
            return new Decision(true, null);
        }

        static Decision deny(String reason) {
            return new Decision(false, reason);
        }

        /**
         * Converts the verdict into the runtime's authorization result shape.
         *
         * @return the decision as a runtime {@link AuthorizationResult}
         */
        public AuthorizationResult toAuthorizationResult() {
            return allowed ? AuthorizationResult.allow() : AuthorizationResult.deny(reason);
        }
    }
}

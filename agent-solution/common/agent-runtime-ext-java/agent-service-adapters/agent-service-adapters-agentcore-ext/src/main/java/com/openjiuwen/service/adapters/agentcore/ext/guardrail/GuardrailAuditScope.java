/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import com.openjiuwen.service.spec.dto.ServeRequest;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Carries the identity of the request being served to whatever the guardrail decides during it.
 *
 * <p>The identity is on the request object all along; the problem is that the guardrail's audit
 * callback happens deep inside the agent loop, where the request is long out of scope. The loop
 * does not run on the thread that entered the service either: agent-core moves it onto its own
 * task and stream threads, so nothing bound to the entering thread is visible there. What does
 * reach the loop is the session, and the runner session is keyed by the conversation. The scope is
 * therefore registered under the conversation identifier, and the callback looks it up through the
 * session it runs in.</p>
 *
 * <p>Every value is server-side. Tenant comes from the ingress header the protocol adapter mapped
 * onto the request, and the task identifier is written by the adapter after it strips any
 * client-supplied value of the same name, so neither can be spoofed by a caller.</p>
 *
 * @since 0.1.1
 */
public final class GuardrailAuditScope implements AutoCloseable {
    /** Metadata key the runtime writes this task's identifier under, server-side. */
    private static final String TASK_ID_KEY = "runtime.parentTaskId";

    private static final Map<String, Bound> BY_CONVERSATION = new ConcurrentHashMap<>();

    private final String key;

    private final Bound bound;

    private final Bound previous;

    private GuardrailAuditScope(String key, Bound bound, Bound previous) {
        this.key = key;
        this.bound = bound;
        this.previous = previous;
    }

    /**
     * Registers the request identity under its conversation.
     *
     * <p>A request without a conversation registers nothing: the loop could not find it again.</p>
     *
     * @param request the request being served; null registers nothing
     * @return a scope to close when the request is done, restoring whatever was registered before
     * @since 0.1.1
     */
    public static GuardrailAuditScope open(ServeRequest request) {
        // Keyed by the raw value: it is exactly what the runner uses as the session identifier.
        String conversationId = request == null ? null : request.getConversationId();
        if (conversationId == null || conversationId.isBlank()) {
            return new GuardrailAuditScope(null, null, null);
        }
        Bound bound = new Bound(text(conversationId), text(request.getTenantId()), taskIdOf(request));
        return new GuardrailAuditScope(conversationId, bound, BY_CONVERSATION.put(conversationId, bound));
    }

    /**
     * Returns the identity registered for a conversation.
     *
     * @param conversationId conversation the callback runs in
     * @return registered identity, empty when no served request is registered under it
     * @since 0.1.1
     */
    public static Optional<Bound> find(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(BY_CONVERSATION.get(conversationId));
    }

    @Override
    public void close() {
        if (key == null) {
            return;
        }
        // Conditional on both sides: a scope that is no longer the registered one leaves the
        // current registration alone instead of wiping or overwriting it.
        if (previous == null) {
            BY_CONVERSATION.remove(key, bound);
        } else {
            BY_CONVERSATION.replace(key, bound, previous);
        }
    }

    private static String taskIdOf(ServeRequest request) {
        Map<String, Object> metadata = request.getMetadata();
        if (metadata == null) {
            return "";
        }
        return metadata.get(TASK_ID_KEY) instanceof String taskId ? text(taskId) : "";
    }

    private static String text(String value) {
        return value == null ? "" : value.trim();
    }

    /**
     * The identity of one served request.
     *
     * @param conversationId conversation identifier
     * @param tenantId tenant identifier, empty when absent
     * @param taskId task identifier, empty when absent
     * @since 0.1.1
     */
    public record Bound(String conversationId, String tenantId, String taskId) {
    }
}

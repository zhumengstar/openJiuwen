/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.continuation;

import com.openjiuwen.core.session.AgentSessionApi;

import java.util.Optional;

/**
 * Optional terminal reply after successful recognition and discovery find no local capability.
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface UnmatchedIntentHandler {
    /**
     * Return empty to propagate the standard intent-switch signal, or a terminal reply to end processing.
     * The reply may be plain text or a serialized business result. This hook does not authorize delegation.
     * Analysis failures and switch-limit failures do not invoke this hook.
     *
     * @param request unmatched request context
     * @return optional terminal reply
     */
    Optional<String> reply(Request request);

    record Request(String userQuery, String intent, int switchCount, AgentSessionApi session) { }

    /**
     * Creates the default handler that propagates the switch signal.
     *
     * @return propagation handler
     */
    static UnmatchedIntentHandler propagate() {
        return request -> Optional.empty();
    }
}

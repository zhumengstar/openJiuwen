/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.hosted.react;

import com.openjiuwen.service.adapters.common.security.ExternalOutboundSecuritySupport;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.controller.a2a.client.A2ARemoteAgentClient;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.app.controller.a2a.client.RemoteTaskResultHook;
import com.openjiuwen.service.app.controller.a2a.client.WeightedRandomCandidateSelector;

import java.util.concurrent.CompletableFuture;

/**
 * Compatibility caller that supports the process-wide remote directory only.
 *
 * <p>The class deliberately inherits the default {@link #bindCatalog} behavior. It models a
 * pre-hosting custom caller while preserving real A2A calls against the global directory.
 *
 * @since 0.1.2
 */
final class LegacyGlobalRemoteAgentCaller implements RemoteAgentCaller, AutoCloseable {
    private final A2ARemoteAgentClient delegate;

    LegacyGlobalRemoteAgentCaller(A2ARemoteAgentCardRegistry registry, int maxConcurrency,
            ExternalOutboundSecuritySupport securitySupport, RemoteTaskResultHook resultHook) {
        this.delegate = new A2ARemoteAgentClient(registry, maxConcurrency, securitySupport,
                new WeightedRandomCandidateSelector(), resultHook);
    }

    @Override
    public CompletableFuture<RemoteCallOutcome> callOutcome(RemoteCall call, EventObserver eventObserver) {
        return delegate.callOutcome(call, eventObserver);
    }

    @Override
    public void close() {
        delegate.shutdown();
    }
}

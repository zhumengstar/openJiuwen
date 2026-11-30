/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.versatile.controller.handoff;

import com.openjiuwen.service.adapters.versatile.controller.handoff.gateway.A2AGatewayRemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.A2ARemoteAgentClient;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;

/**
 * Rewrites the outbound A2A contextId with the resolved target agentId prefix
 * ({@code <agentId>-<原contextId>}) so the downstream runtime receives a
 * per-target contextId distinct from the local conversation id.
 *
 * <p>The derivation is deterministic — the runtime coordinator recomputes the
 * original contextId for every call of one delegation chain (initial call and
 * INPUT_REQUIRED 续调 alike), so both are rewritten to the same value and the
 * remote task resume chain stays intact. An already-prefixed contextId or a
 * blank one passes through unchanged.
 *
 * @since 0.1.0
 */
public final class ForwardContextIdRemoteAgentCaller implements RemoteAgentCaller {
    private static final Logger log = LoggerFactory.getLogger(ForwardContextIdRemoteAgentCaller.class);
    private static final String PREFIX_SEPARATOR = "-";

    private final RemoteAgentCaller delegate;

    /**
     * Creates the contextId-prefix decorator.
     *
     * @param delegate underlying remote caller (runtime standard client or
     *         A2A gateway caller — the rewrite is delegate-agnostic)
     */
    public ForwardContextIdRemoteAgentCaller(RemoteAgentCaller delegate) {
        this.delegate = delegate;
    }

    @Override
    public CompletableFuture<RemoteCallOutcome> callOutcome(RemoteCall call,
            EventObserver eventObserver) {
        return delegate.callOutcome(rewrite(call), eventObserver);
    }

    private static RemoteCall rewrite(RemoteCall call) {
        return new RemoteCall(call.agentName(), call.message(),
                prefixedContextId(call.agentName(), call.contextId()), call.taskId(),
                call.metadata(), call.messageMetadata(), call.isCallerStreaming());
    }

    /**
     * {@code agentId + "-" + contextId}；已带同目标前缀或空白原值不重复改写。
     *
     * @param agentId 已解析的目标 agent 标识
     * @param contextId 原始 contextId
     * @return 改写后的 contextId
     */
    static String prefixedContextId(String agentId, String contextId) {
        if (contextId == null || contextId.isBlank()) {
            return contextId;
        }
        String prefix = agentId + PREFIX_SEPARATOR;
        return contextId.startsWith(prefix) ? contextId : prefix + contextId;
    }

    /**
     * Closes the owned delegate caller ({@link A2ARemoteAgentClient} or the
     * A2A gateway caller) when the application stops. The wrapped gateway
     * caller is not a Spring bean, so its {@code @PreDestroy} never fires
     * without this cascade.
     */
    @PreDestroy
    public void shutdown() {
        if (delegate instanceof A2ARemoteAgentClient client) {
            client.shutdown();
        } else if (delegate instanceof A2AGatewayRemoteAgentCaller gateway) {
            gateway.shutdown();
        } else {
            log.debug("shutdown skipped: delegate {} holds no cascade-closable resources",
                    delegate.getClass().getName());
        }
    }
}

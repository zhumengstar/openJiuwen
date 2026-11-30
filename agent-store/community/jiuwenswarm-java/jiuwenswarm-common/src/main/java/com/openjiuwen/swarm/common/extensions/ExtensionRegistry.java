/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

import com.openjiuwen.swarm.common.security.CryptoProvider;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/** Process-local registry for loaded extensions and ordered hooks. */
public interface ExtensionRegistry {
    ExtensionConfig getConfig();
    void registerExtension(BaseExtension extension);
    Optional<BaseExtension> unregisterExtension(String extensionId);
    List<BaseExtension> getExtensions();
    <T extends BaseExtension> Optional<T> findExtension(Class<T> type);
    void registerHook(String event, HookHandler handler, int priority);
    void unregisterHook(String event, HookHandler handler);
    CompletableFuture<Void> trigger(String event, Object context);

    default AgentServerClientExtension<?> getAgentServerClientExtension() {
        return findExtension(AgentServerClientExtension.class).orElse(null);
    }

    default CryptoProvider getCryptoProvider() {
        return findExtension(CryptoUtility.class).map(CryptoUtility::getCrypto).orElse(null);
    }

    default ThirdAgentExtension<?> getThirdAgentExtension() {
        return findExtension(ThirdAgentExtension.class).orElse(null);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.registry;

import com.openjiuwen.service.app.lifecycle.DefaultAgentReadiness;

/**
 * Publishes readiness only after registration and request consumption are ready.
 *
 * @since 2026-09-20
 */
public final class RuntimeRegistryReadiness extends DefaultAgentReadiness {
    private volatile boolean publicationReady;

    /** {@inheritDoc} */
    @Override
    public boolean isAgentLoaded() {
        return super.isAgentLoaded() && publicationReady;
    }

    /**
     * Returns the initialization result without publishing readiness.
     *
     * @return whether the Agent initialized successfully and is not shutting down
     */
    public boolean isAgentInitialized() {
        return super.isAgentLoaded();
    }

    /**
     * Opens or closes the external readiness gate.
     *
     * @param ready whether registration and local consumption are ready
     */
    public void markPublicationReady(boolean ready) {
        publicationReady = ready;
    }
}

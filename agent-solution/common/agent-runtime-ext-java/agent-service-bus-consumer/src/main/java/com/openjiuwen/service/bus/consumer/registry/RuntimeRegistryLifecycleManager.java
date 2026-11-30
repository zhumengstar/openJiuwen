/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.registry;

import com.openjiuwen.service.bus.consumer.registry.RegistryV2RegistrationClient.RegistryV2ApiException;
import com.openjiuwen.service.app.lifecycle.AgentLifecycleManager;
import com.openjiuwen.service.bus.consumer.runtime.BrokerConsumerLifecycle;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.Optional;

/**
 * Orders Agent initialization, registration, request consumption and shutdown.
 *
 * @since 2026-09-20
 */
public final class RuntimeRegistryLifecycleManager implements AgentLifecycleManager {
    private static final Logger LOG = LoggerFactory.getLogger(RuntimeRegistryLifecycleManager.class);

    private final AgentLifecycleManager delegate;

    private final RuntimeRegistryReadiness readiness;

    private final Optional<RuntimeAgentRegistration> registration;

    private final Optional<BrokerConsumerLifecycle> consumer;

    private boolean initialized;

    private boolean closed;

    /**
     * Creates the coordinator for Bus and HTTP-only registration hosts.
     *
     * @param delegate standard runtime lifecycle
     * @param readiness initialization and publication state
     * @param registration optional self-registration
     * @param consumer optional Bus request consumer
     */
    public RuntimeRegistryLifecycleManager(AgentLifecycleManager delegate, RuntimeRegistryReadiness readiness,
            Optional<RuntimeAgentRegistration> registration, Optional<BrokerConsumerLifecycle> consumer) {
        this.delegate = Objects.requireNonNull(delegate);
        this.readiness = Objects.requireNonNull(readiness);
        this.registration = Objects.requireNonNull(registration);
        this.consumer = Objects.requireNonNull(consumer);
    }

    /** {@inheritDoc} */
    @Override
    public synchronized void runInitPhase() {
        if (initialized || closed) {
            return;
        }
        initialized = true;
        boolean started = false;
        try {
            delegate.runInitPhase();
            if (!readiness.isAgentInitialized()) {
                return;
            }
            registration.ifPresent(RuntimeAgentRegistration::register);
            consumer.ifPresent(BrokerConsumerLifecycle::start);
            readiness.markPublicationReady(true);
            started = true;
        } finally {
            if (!started) {
                readiness.markPublicationReady(false);
                deregister();
            }
        }
    }

    /** {@inheritDoc} */
    @Override
    public synchronized void runShutdownPhase() {
        if (closed) {
            return;
        }
        closed = true;
        readiness.markPublicationReady(false);
        try {
            consumer.ifPresent(BrokerConsumerLifecycle::stop);
        } finally {
            try {
                deregister();
            } finally {
                delegate.runShutdownPhase();
            }
        }
    }

    /** {@inheritDoc} */
    @Override
    public void interrupt(String conversationId) {
        delegate.interrupt(conversationId);
    }

    private void deregister() {
        try {
            registration.ifPresent(RuntimeAgentRegistration::deregister);
        } catch (RegistryV2ApiException failure) {
            LOG.warn("Runtime deregistration failed; resource shutdown continues (type={})",
                    failure.getClass().getSimpleName());
        }
    }
}

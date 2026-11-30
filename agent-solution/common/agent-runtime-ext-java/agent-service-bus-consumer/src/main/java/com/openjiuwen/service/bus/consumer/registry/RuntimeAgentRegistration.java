/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.registry;

import com.openjiuwen.service.bus.consumer.registry.RegistryV2RegistrationClient.InstanceGoneException;
import com.openjiuwen.service.bus.consumer.registry.RegistryV2RegistrationClient.RegistrationAck;
import com.openjiuwen.service.bus.consumer.registry.RegistryV2RegistrationClient.RegistryV2ApiException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Publishes the runtime registration once through the RDC unified API v2 face
 * and keeps it alive: register runs A1, a daemon worker sends A2 heartbeats at
 * the server-decreed interval and re-registers on the heartbeat 404
 * (self-healing, FEAT-048 v2 A2), and deregister stops the worker and runs the
 * idempotent A3. Only a successfully published registration is retained so
 * shutdown deregisters exactly that instance; the worker stops through a
 * volatile flag, never through interruption.
 *
 * @since 2026-09-20
 */
public final class RuntimeAgentRegistration {
    private static final Logger LOG = LoggerFactory.getLogger(RuntimeAgentRegistration.class);

    private final RegistryV2RegistrationClient client;

    private final Supplier<RuntimeRegistrationSpec> supplier;

    private final RuntimeAgentRegistrationFactory factory;

    private Optional<RuntimeRegistrationSpec> registered = Optional.empty();

    private volatile boolean heartbeating;

    private volatile long heartbeatIntervalMillis = TimeUnit.SECONDS.toMillis(10L);

    private volatile String instanceId;

    private ThreadPoolExecutor heartbeatExecutor;

    /**
     * Creates the registration lifecycle component.
     *
     * @param client RDC unified API v2 registration client
     * @param supplier runtime registration source
     * @param factory validator shared by configuration and custom sources
     */
    public RuntimeAgentRegistration(RegistryV2RegistrationClient client,
            Supplier<RuntimeRegistrationSpec> supplier, RuntimeAgentRegistrationFactory factory) {
        this.client = Objects.requireNonNull(client);
        this.supplier = Objects.requireNonNull(supplier);
        this.factory = Objects.requireNonNull(factory);
    }

    /**
     * Registers once, retaining only a successfully published registration and
     * starting the heartbeat worker for it.
     */
    public synchronized void register() {
        if (registered.isPresent()) {
            return;
        }
        RuntimeRegistrationSpec spec = supplier.get();
        factory.validate(spec);
        RegistrationAck ack = client.register(spec);
        registered = Optional.of(spec);
        instanceId = ack.instanceId();
        heartbeatIntervalMillis = TimeUnit.SECONDS.toMillis(ack.heartbeatIntervalSeconds());
        startHeartbeatWorker(spec);
        LOG.info("Runtime instance registered: agentId={}, instanceId={}, heartbeatIntervalSeconds={}",
                spec.agentId(), ack.instanceId(), ack.heartbeatIntervalSeconds());
    }

    /**
     * Stops the heartbeat worker and deregisters the successful registration
     * once, before client destruction.
     */
    public synchronized void deregister() {
        heartbeating = false;
        if (heartbeatExecutor != null) {
            heartbeatExecutor.shutdown();
        }
        Optional<RuntimeRegistrationSpec> previous = registered;
        registered = Optional.empty();
        previous.ifPresent(spec -> client.deregister(spec.tenantId(), spec.agentId(), instanceId));
    }

    private void startHeartbeatWorker(RuntimeRegistrationSpec spec) {
        heartbeating = true;
        heartbeatExecutor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), heartbeatThreadFactory());
        heartbeatExecutor.execute(() -> heartbeatLoop(spec));
    }

    /**
     * Builds the single daemon heartbeat worker through the default thread
     * factory instead of a direct {@code new Thread} (G.CON.12).
     *
     * @return thread factory producing the named daemon heartbeat worker
     */
    private ThreadFactory heartbeatThreadFactory() {
        ThreadFactory defaultFactory = Executors.defaultThreadFactory();
        return runnable -> {
            Thread worker = defaultFactory.newThread(runnable);
            worker.setName("bus-registry-heartbeat");
            worker.setDaemon(true);
            worker.setUncaughtExceptionHandler((failed, failure) ->
                    LOG.error("Uncaught failure in heartbeat worker {}", failed.getName(), failure));
            return worker;
        };
    }

    private void heartbeatLoop(RuntimeRegistrationSpec spec) {
        while (heartbeating) {
            if (!sleepInterval()) {
                return;
            }
            if (!heartbeating) {
                return;
            }
            beat(spec);
        }
    }

    /**
     * Sleeps one heartbeat interval.
     *
     * @return {@code false} when the sleep was interrupted (worker exits)
     */
    private boolean sleepInterval() {
        try {
            Thread.sleep(heartbeatIntervalMillis);
            return true;
        } catch (InterruptedException failure) {
            // The worker exits through its volatile flag; interruption only
            // happens during JVM teardown, so returning ends the worker cleanly.
            return false;
        }
    }

    private void beat(RuntimeRegistrationSpec spec) {
        try {
            long interval = client.heartbeat(spec.tenantId(), spec.agentId(), instanceId);
            heartbeatIntervalMillis = TimeUnit.SECONDS.toMillis(interval);
        } catch (InstanceGoneException gone) {
            LOG.warn("Instance heartbeat answered 404 (agentId={}, instanceId={}); re-registering",
                    spec.agentId(), instanceId);
            reRegister(spec);
        } catch (RegistryV2ApiException failure) {
            LOG.warn("Instance heartbeat failed; retrying next interval (agentId={}, type={})",
                    spec.agentId(), failure.getClass().getSimpleName());
        }
    }

    private void reRegister(RuntimeRegistrationSpec spec) {
        try {
            RegistrationAck ack = client.register(spec);
            instanceId = ack.instanceId();
            heartbeatIntervalMillis = TimeUnit.SECONDS.toMillis(ack.heartbeatIntervalSeconds());
            LOG.info("Runtime instance re-registered after removal: agentId={}, instanceId={}",
                    spec.agentId(), ack.instanceId());
        } catch (RegistryV2ApiException failure) {
            LOG.warn("Re-registration failed; retrying next interval (agentId={}, type={})",
                    spec.agentId(), failure.getClass().getSimpleName());
        }
    }
}

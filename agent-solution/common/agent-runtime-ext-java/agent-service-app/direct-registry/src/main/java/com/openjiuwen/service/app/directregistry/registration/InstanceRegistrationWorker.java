/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.registration;

import com.openjiuwen.service.app.directregistry.config.RegistryProperties;
import com.openjiuwen.service.app.directregistry.registration.UnifiedRegistryRegistrationClient.HeartbeatPolicy;
import com.openjiuwen.service.app.directregistry.registration.UnifiedRegistryRegistrationClient.HeartbeatResponse;
import com.openjiuwen.service.app.directregistry.registration.UnifiedRegistryRegistrationClient.InstanceGoneException;
import com.openjiuwen.service.app.directregistry.registration.UnifiedRegistryRegistrationClient.RegistrationCommand;
import com.openjiuwen.service.app.directregistry.registration.UnifiedRegistryRegistrationClient.RegistrationResponse;
import com.openjiuwen.service.app.directregistry.registration.UnifiedRegistryRegistrationClient.UnifiedRegistryApiException;
import com.openjiuwen.service.app.hosting.HostedIngressResolver;
import com.openjiuwen.service.app.hosting.InstanceCatalog;
import com.openjiuwen.service.app.hosting.InstanceDescriptor;

import jakarta.annotation.PreDestroy;

import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.AgentCard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Per-instance registration component (FEAT-062 L2 §4.9): consumes the
 * runtime {@link InstanceCatalog} (both process shapes — hosted multi-instance
 * and standard single-card), registers every published instance through A1,
 * keeps it alive through A2 heartbeats with the server-issued parameters, and
 * deregisters each own instance through A3 on graceful shutdown.
 *
 * <p>Startup fails fast on any registration failure (no running-without-
 * registration state); the hosted catalog's 503 not-ready answer is retried
 * for a bounded window first. A2 404 answers self-heal by re-running A1, which
 * derives the same instanceId for the same address/port.</p>
 *
 * @since 0.1.4
 */
public class InstanceRegistrationWorker {
    private static final Logger log = LoggerFactory.getLogger(InstanceRegistrationWorker.class);

    private static final long READY_POLL_INTERVAL_MS = 1000L;

    private static final int READY_POLL_MAX_ATTEMPTS = 60;

    private static final long SHUTDOWN_TIMEOUT_SECONDS = 5L;

    private static final int DEFAULT_HEARTBEAT_INTERVAL_SECONDS = 10;

    private final InstanceCatalog instanceCatalog;

    private final UnifiedRegistryRegistrationClient client;

    private final RegistryProperties properties;

    private final ScheduledExecutorService heartbeatExecutor;

    private final Map<String, InstanceDescriptor> published = new ConcurrentHashMap<>();

    private final Map<String, String> registeredInstances = new ConcurrentHashMap<>();

    private final Map<String, HeartbeatPolicy> heartbeatPolicies = new ConcurrentHashMap<>();

    private volatile boolean running;

    /**
     * Constructs the worker; no network call happens before the ready event.
     *
     * @param instanceCatalog the runtime instance catalog to consume
     * @param client the unified API registration client
     * @param properties the registry access configuration
     */
    public InstanceRegistrationWorker(InstanceCatalog instanceCatalog, UnifiedRegistryRegistrationClient client,
            RegistryProperties properties) {
        this.instanceCatalog = instanceCatalog;
        this.client = client;
        this.properties = properties;
        this.heartbeatExecutor = new ScheduledThreadPoolExecutor(1, heartbeatThreadFactory());
    }

    /**
     * Registers every published instance and starts the heartbeat loops.
     * Invoked on the ApplicationReadyEvent, after the instance catalog became
     * ready; throws on any registration failure so the process never runs
     * unregistered.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        List<InstanceDescriptor> descriptors = awaitInstances();
        running = true;
        for (InstanceDescriptor descriptor : descriptors) {
            registerInstance(descriptor);
        }
        for (String agentId : registeredInstances.keySet()) {
            scheduleHeartbeat(agentId);
        }
        log.info("Registered {} instance(s) with the unified registry", registeredInstances.size());
    }

    /**
     * Stops the heartbeat loops and deregisters every own instance (A3,
     * best-effort per instance); a crashed process relies on the server-side
     * removal window instead.
     */
    @PreDestroy
    public void stop() {
        running = false;
        heartbeatExecutor.shutdown();
        try {
            if (!heartbeatExecutor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                heartbeatExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            heartbeatExecutor.shutdownNow();
        }
        deregisterAll();
    }

    private void registerInstance(InstanceDescriptor descriptor) {
        try {
            RegistrationResponse response = client.register(descriptor.agentId(), commandOf(descriptor));
            published.put(descriptor.agentId(), descriptor);
            registeredInstances.put(descriptor.agentId(), response.instanceId());
            heartbeatPolicies.put(descriptor.agentId(), response.heartbeat());
            log.info("Registered agent '{}' as instance '{}' (heartbeat {}s, ttl {}s)", descriptor.agentId(),
                    response.instanceId(), response.heartbeat().intervalSeconds(), response.heartbeat().ttlSeconds());
        } catch (UnifiedRegistryApiException e) {
            throw new IllegalStateException("Instance registration failed for agent '" + descriptor.agentId()
                    + "' (status " + e.status() + "): " + e.getMessage()
                    + "; check openjiuwen.service.a2a.registry.base-url reachability, the Bearer token, and the "
                    + "tenant-id before restarting", e);
        }
    }

    private RegistrationCommand commandOf(InstanceDescriptor descriptor) {
        return RegistrationCommand.minimal(properties.getRegistration().getAddress(),
                properties.getRegistration().getPort(), descriptor.endpointPath(),
                cardJson(descriptor.card()));
    }

    private static String cardJson(AgentCard card) {
        try {
            return JsonUtil.toJson(card);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize the agent card of the registrable instance: "
                    + e.getMessage(), e);
        }
    }

    private void scheduleHeartbeat(String agentId) {
        heartbeatExecutor.schedule(() -> heartbeatLoop(agentId), heartbeatIntervalSeconds(agentId), TimeUnit.SECONDS);
    }

    private void heartbeatLoop(String agentId) {
        if (!running) {
            return;
        }
        try {
            heartbeatOnce(agentId);
        } catch (InstanceGoneException e) {
            log.warn("Instance of agent '{}' was removed server-side, re-registering (self-healing)", agentId);
            reRegister(agentId);
        } catch (UnifiedRegistryApiException e) {
            log.warn("Heartbeat of agent '{}' failed, retrying next cycle: {}", agentId, e.getMessage());
        }
        if (!running) {
            return;
        }
        heartbeatExecutor.schedule(() -> heartbeatLoop(agentId), heartbeatIntervalSeconds(agentId), TimeUnit.SECONDS);
    }

    private void heartbeatOnce(String agentId) {
        HeartbeatResponse response = client.heartbeat(agentId, registeredInstances.get(agentId));
        heartbeatPolicies.put(agentId, response.heartbeat());
    }

    private void reRegister(String agentId) {
        InstanceDescriptor descriptor = published.get(agentId);
        if (descriptor == null) {
            log.error("Cannot re-register agent '{}': no published descriptor is held", agentId);
            return;
        }
        try {
            RegistrationResponse response = client.register(agentId, commandOf(descriptor));
            registeredInstances.put(agentId, response.instanceId());
            heartbeatPolicies.put(agentId, response.heartbeat());
            log.info("Re-registered agent '{}' as instance '{}' after server-side removal", agentId,
                    response.instanceId());
        } catch (UnifiedRegistryApiException e) {
            log.error("Re-registration of agent '{}' failed, will retry on the next heartbeat: {}", agentId,
                    e.getMessage());
        }
    }

    private long heartbeatIntervalSeconds(String agentId) {
        HeartbeatPolicy policy = heartbeatPolicies.get(agentId);
        if (policy == null || policy.intervalSeconds() <= 0) {
            return DEFAULT_HEARTBEAT_INTERVAL_SECONDS;
        }
        return policy.intervalSeconds();
    }

    private List<InstanceDescriptor> awaitInstances() {
        for (int attempt = 1; attempt <= READY_POLL_MAX_ATTEMPTS; attempt++) {
            try {
                List<InstanceDescriptor> descriptors = instanceCatalog.instances();
                if (!descriptors.isEmpty()) {
                    return descriptors;
                }
                throw new IllegalStateException("No registrable instance is exposed by the InstanceCatalog; "
                        + "registration is enabled but the process publishes no instances");
            } catch (HostedIngressResolver.SelectionException e) {
                if (e.status() != 503) {
                    throw e;
                }
                log.info("Instance catalog not ready yet (attempt {}/{}), retrying in {}ms", attempt,
                        READY_POLL_MAX_ATTEMPTS, READY_POLL_INTERVAL_MS);
                sleepBeforeNextPoll();
            }
        }
        throw new IllegalStateException("Instance catalog did not become ready within " + READY_POLL_MAX_ATTEMPTS
                + " attempts; hosted runtimes never published, registration cannot start");
    }

    private void sleepBeforeNextPoll() {
        try {
            Thread.sleep(READY_POLL_INTERVAL_MS);
        } catch (InterruptedException e) {
            throw new IllegalStateException("Interrupted while waiting for the instance catalog readiness", e);
        }
    }

    private void deregisterAll() {
        int count = registeredInstances.size();
        for (Map.Entry<String, String> entry : registeredInstances.entrySet()) {
            client.deregister(entry.getKey(), entry.getValue());
        }
        registeredInstances.clear();
        log.info("Deregistered {} instance(s) from the unified registry", count);
    }

    private static ThreadFactory heartbeatThreadFactory() {
        ThreadFactory defaultFactory = Executors.defaultThreadFactory();
        return runnable -> {
            Thread thread = defaultFactory.newThread(runnable);
            thread.setName("a2a-registry-heartbeat");
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler(
                    (t, ex) -> log.error("Uncaught exception in registry heartbeat thread", ex));
            return thread;
        };
    }
}

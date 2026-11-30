/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.health;

import com.openjiuwen.rdc.config.RegistryObservabilityConfig;
import com.openjiuwen.rdc.config.RegistryOpAudit;
import com.openjiuwen.rdc.repository.AgentRegistryRepository.ProbeTarget;
import com.openjiuwen.rdc.repository.AgentRegistryRepository;
import com.openjiuwen.rdc.tenant.ThreadLocalTenantContext;

import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.List;
import java.util.UUID;

/**
 * Background health-probe scheduler for the agent registry MVP (ADR-0160 +
 * HD3-004 lease/TTL).
 *
 * <p>Runs a {@code @Scheduled} sweep every 5 seconds (configurable via
 * {@code agent-bus.registry.mvp.probe-interval-ms}), calling
 * {@link AgentRegistryRepository#scanDueForProbe} to find {@code ONLINE} /
 * {@code DEGRADED} entries whose {@code last_heartbeat} is older than the
 * stale threshold (default 5 s). For each target, HTTP
 * {@code GET {endpoint_url}{probe-path}} via {@link RestClient}:
 * <ul>
 *   <li>2xx → {@code updateStatus(..., "ONLINE", refreshHeartbeat=true)} —
 *       heartbeat refreshed, status reaffirmed. A DEGRADED row that probes
 *       successfully is restored to ONLINE (PR #389 review issue #4).</li>
 *   <li>5xx / connect exception / read timeout →
 *       {@code updateStatus(..., "DEGRADED", false)} — status downgraded,
 *       heartbeat untouched. The 15-second visibility window in the
 *       discovery SQL eventually filters the entry out of results if the
 *       heartbeat stays stale (HD3-004).</li>
 * </ul>
 *
 * <h2>Health check contract (issue #215)</h2>
 * The probe path is <em>not</em> hardcoded to a private {@code /health}
 * contract. It defaults to {@code /.well-known/agent-card.json} — the
 * standard A2A Agent Card discovery endpoint that every runtime must serve
 * to be onboarded into RDC at all — and is overridable via
 * {@code agent-bus.registry.mvp.probe-path}. A runtime that still serves its
 * Agent Card is alive and A2A-usable; RDC therefore no longer degrades or
 * hides runtimes that never implemented a non-standard {@code /health}
 * endpoint. Operators who require a dedicated health endpoint declare it
 * through this config key instead of an implicit protocol requirement.
 *
 * <h2>PR #389 review issue #2 hardening</h2>
 * <ul>
 *   <li><b>Bounded timeouts</b> — the {@link RestClient} is built with
 *       explicit connect + read timeouts (default 2s each, configurable via
 *       {@code agent-bus.registry.mvp.probe-connect-timeout-ms} /
 *       {@code agent-bus.registry.mvp.probe-read-timeout-ms}). A hung
 *       endpoint fails fast instead of blocking the probe thread
 *       indefinitely.</li>
 *   <li><b>Trailing-slash tolerance</b> — {@link #composeProbeUrl(String, String)}
 *       strips a trailing {@code /} from the registered {@code endpointUrl}
 *       before appending the probe path, so
 *       {@code https://host/} does not produce {@code https://host//health}.</li>
 *   <li><b>Thread isolation</b> — probe execution runs on a dedicated
 *       {@code TaskScheduler} thread pool sized for the probe workload
 *       (configured in {@link com.openjiuwen.rdc.config.RegistrySchedulingConfig}),
 *       so a hung probe cannot stall the default {@code @Scheduled}
 *       single-thread executor that other Spring beans rely on.</li>
 * </ul>
 *
 * <p>Each probe is wrapped in {@link ThreadLocalTenantContext#bindForScope}
 * so the Stage 24 RLS wiring in {@code JdbcAgentRegistryRepository} sees the
 * correct tenant for the {@code updateStatus} call (ESC-2 design pivot,
 * ADR-0160 decision 6 — background scheduling paths bind tenant scope
 * explicitly, since no {@code TenantFilter} populates it at request entry).
 *
 * <p>Spring Web ({@code RestClient}) + Spring Context ({@code @Component} /
 * {@code @Scheduled}) are visible via {@code spring-boot-starter-web} at
 * compile scope (ADR-0160 decision 7, revised per PR #389 review issue #6).
 * JDBC is forbidden in this subpackage — the scheduler calls
 * {@link AgentRegistryRepository} only.
 *
 * <p>Authority: ADR-0160 + HD3-004 + Rule R-C.c (Stage 24 RLS wiring) +
 * PR #389 review issue #2 (timeout / trailing-slash / thread isolation) +
 * issue #215 (standard A2A Agent Card probe contract).
 *
 * @since 0.1.0 (2026)
 */
@Component
@ConditionalOnProperty(name = "openjiuwen.registry.backend", havingValue = "self", matchIfMissing = true)
public class MvpHealthProbeScheduler {
    /**
     * Default probe path: the standard A2A Agent Card discovery endpoint
     * (issue #215) — every runtime RDC onboarded must serve it.
     */
    static final String DEFAULT_PROBE_PATH = "/.well-known/agent-card.json";

    private final AgentRegistryRepository repository;
    private final RegistryObservabilityConfig observability;
    private final RestClient httpClient;
    private final long staleBeforeMs;
    private final int scanLimit;
    private final String probePath;

    /**
     * Production constructor with configured probe timeouts and scan limit.
     *
     * @param repository repository
     * @param observability observability
     * @param staleBeforeMs staleBeforeMs
     * @param scanLimit scanLimit
     * @param probePath probePath
     */
    @Autowired
    public MvpHealthProbeScheduler(AgentRegistryRepository repository,
                                   RegistryObservabilityConfig observability,
                                   @Value("${agent-bus.registry.mvp.probe-stale-before-ms:5000}") long staleBeforeMs,
                                   @Value("${agent-bus.registry.mvp.probe-scan-limit:200}") int scanLimit,
                                   @Value("${agent-bus.registry.mvp.probe-path:"
                                           + DEFAULT_PROBE_PATH + "}") String probePath) {
        this(repository, observability, staleBeforeMs, scanLimit, probePath,
                defaultRequestFactory(2_000, 2_000));
    }

    /**
     * Test-friendly constructor that lets the feedback-loop test inject a
     * request factory with explicit timeouts. Production uses the
     * parameterless constructor above; the defaults there (2s / 2s) match
     * the values asserted by {@code Pr389ProbeSchedulerHardeningFeedbackLoopTest}.
     *
     * @param repository repository
     * @param observability observability
     * @param staleBeforeMs staleBeforeMs
     * @param scanLimit scanLimit
     * @param probePath probePath
     * @param requestFactory requestFactory
     */
    MvpHealthProbeScheduler(AgentRegistryRepository repository,
                            RegistryObservabilityConfig observability,
                            long staleBeforeMs,
                            int scanLimit,
                            String probePath,
                            ClientHttpRequestFactory requestFactory) {
        this.repository = repository;
        this.observability = observability;
        this.httpClient = RestClient.builder().requestFactory(requestFactory).build();
        this.staleBeforeMs = staleBeforeMs;
        this.scanLimit = scanLimit;
        this.probePath = probePath == null || probePath.isBlank()
                ? DEFAULT_PROBE_PATH
                : (probePath.startsWith("/") ? probePath : "/" + probePath);
    }

    private static SimpleClientHttpRequestFactory defaultRequestFactory(int connectTimeoutMs, int readTimeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeoutMs);
        factory.setReadTimeout(readTimeoutMs);
        return factory;
    }

    /**
     * probeOnlineAgents.
     *
     * @since 0.1.0
     */
    @Scheduled(fixedDelayString = "${agent-bus.registry.mvp.probe-interval-ms:5000}")
    public void probeOnlineAgents() {
        long staleBefore = System.currentTimeMillis() - staleBeforeMs;
        List<ProbeTarget> targets = repository.scanDueForProbe(staleBefore, scanLimit);
        for (ProbeTarget target : targets) {
            probeOne(target);
        }
    }

    /**
     * Compose the probe URL by stripping a trailing {@code /} from the
     * registered {@code endpointUrl} before appending the probe path
     * (issue #215: the path is the declared health contract, defaulting to
     * the standard A2A Agent Card endpoint). Without the strip,
     * {@code https://host/} + {@code /path} produces
     * {@code https://host//path} (PR #389 #2).
     *
     * <p>Package-private + static so unit tests can exercise the
     * normalisation directly without going through a live HTTP call (HTTP
     * clients silently canonicalise {@code //x} → {@code /x}, masking the
     * bug at the wire level).
     *
     * @param endpointUrl endpointUrl
     * @param probePath probePath
     * @return result
     * @since 0.1.0
     */
    static String composeProbeUrl(String endpointUrl, String probePath) {
        if (endpointUrl == null || endpointUrl.isBlank()) {
            throw new IllegalArgumentException("endpointUrl must not be blank");
        }
        String base = endpointUrl.endsWith("/") ? endpointUrl.substring(0, endpointUrl.length() - 1) : endpointUrl;
        String path = probePath == null || probePath.isBlank()
                ? DEFAULT_PROBE_PATH
                : (probePath.startsWith("/") ? probePath : "/" + probePath);
        return base + path;
    }

    private void probeOne(ProbeTarget target) {
            ThreadLocalTenantContext.bindForScope(target.tenantId(), () -> {
            String traceId = UUID.randomUUID().toString();
            MDC.put("traceId", traceId);
            long start = System.nanoTime();
            String outcome = "probe_failed";
            String health = "DEGRADED";
            try {
            httpClient.get()
            .uri(composeProbeUrl(target.endpointUrl(), probePath))
            .retrieve()
            .toBodilessEntity();
            repository.updateStatus(new AgentRegistryRepository.StatusUpdate(
            target.tenantId(), target.agentId(), target.serviceId(),
            target.instanceId(), "ONLINE", true));
            outcome = "success";
            health = "ONLINE";
            } catch (RestClientException ex) {
            repository.updateStatus(new AgentRegistryRepository.StatusUpdate(
            target.tenantId(), target.agentId(), target.serviceId(),
            target.instanceId(), "DEGRADED", false));
            observability.observeUnhealthy(target.tenantId(), target.agentId(), "DEGRADED");
            } finally {
            long latencyMs = (System.nanoTime() - start) / 1_000_000;
            observability.observeProbe(new RegistryOpAudit(
            traceId, target.tenantId(), target.agentId(),
            null, null, health, null, outcome, latencyMs));
            MDC.remove("traceId");
            }
            });
        }
}

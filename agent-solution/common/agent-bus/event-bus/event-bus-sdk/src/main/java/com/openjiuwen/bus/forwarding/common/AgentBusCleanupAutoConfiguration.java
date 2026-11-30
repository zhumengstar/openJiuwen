/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.common;

import com.openjiuwen.bus.forwarding.runtime.EpochClock;
import com.openjiuwen.bus.forwarding.runtime.ForwardingCleanupScheduler;
import com.openjiuwen.bus.forwarding.runtime.ForwardingCleanupWorker;
import com.openjiuwen.bus.forwarding.runtime.persistence.jdbc.JdbcForwardingCleanup;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.CleanupPolicy;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.time.Duration;

import javax.sql.DataSource;

/**
 * Terminal-row TTL cleanup auto-configuration (v830 P1 gap) — the durable
 * outbox/inbox rows a long-running deployment accumulates are swept by a cleanup
 * worker running <b>in every embedding process, against that process's own
 * database</b> (whoever produces the rows cleans them: gateway, relay, any durable
 * producer). Assembled only when the reliability layer is (a {@link DataSource} on
 * the classpath + {@code agent-bus.reliability.enabled}) — with no datasource there
 * are no tables to clean.
 *
 * <p><b>Conditional.</b> Two {@link ConditionalOnProperty @ConditionalOnProperty}
 * gates, AND-composed (repeatable since Boot 4): the reliability kill-switch (cleanup
 * stops with the JDBC layer it sweeps) and its own
 * {@code agent-bus.cleanup.enabled} kill-switch (default on; set {@code false} to
 * suppress the whole assembly — the rollback path).
 *
 * <p><b>Dedicated scheduler slice.</b> The {@code busCleanupTaskScheduler} bean
 * (pool 1, {@code bus-cleanup-} prefix, {@code destroyMethod = "shutdown"}) is the
 * {@code EventBusRelaySchedulingConfig} pattern: a hung cleanup batch blocks only
 * its own thread, never the relay ticks or the global {@code @Scheduled} pool. The
 * {@link ForwardingCleanupScheduler} lifecycle only cancels its future; the pool's
 * lifecycle belongs to this bean definition.
 *
 * <p><b>Policy mapping.</b> The worker receives two immutable
 * {@link CleanupPolicy}s — outbox and inbox carry independent retention horizons
 * ({@code agent-bus.cleanup.outbox.*} / {@code agent-bus.cleanup.inbox.*}) — while
 * the budget knobs (batch size, row/time budget, advisory lock) are shared.
 *
 * <p>Package: {@code forwarding.common} — the Spring-licensed shared-config plane
 * (ADR-0163); no RocketMQ types.
 *
 * <p>Authority: {@code event-bus-DB-outbox-inbox-终态数据TTL清理-修改方案.md} (v2) §4.5.
 *
 * @since 0.1.0
 */
@AutoConfiguration
@ConditionalOnClass({DataSource.class, ForwardingCleanupPort.class})
@ConditionalOnProperty(prefix = "agent-bus.reliability", name = "enabled",
        havingValue = "true", matchIfMissing = true)
@ConditionalOnProperty(prefix = "agent-bus.cleanup", name = "enabled",
        havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(AgentBusCleanupProperties.class)
public class AgentBusCleanupAutoConfiguration {
    /**
     * JDBC cleanup adapter — the terminal-row sweep against the embedding process's
     * own datasource. Pins one connection per purge run for the session-level
     * advisory lock (see {@link JdbcForwardingCleanup}).
     *
     * @param dataSource the JDBC datasource for the outbox/inbox tables
     * @return a durable JDBC cleanup port
     */
    @Bean
    @ConditionalOnMissingBean
    ForwardingCleanupPort forwardingCleanupPort(DataSource dataSource) {
        return new JdbcForwardingCleanup(dataSource, EpochClock.SYSTEM);
    }

    /**
     * Cleanup worker — one synchronous tick, fault-contained (never throws). The log
     * line carries the per-process instance id (from {@code agent-bus.instance-id},
     * randomly generated when unset) so multi-instance deployments attribute cleanup
     * runs.
     *
     * @param port       the cleanup port
     * @param props      the cleanup knobs (retentions per table, shared budget)
     * @param brokerProps the shared broker properties supplying the instance id
     *                   (absent in bare-assembly contexts → random fallback)
     * @return the cleanup worker bound to the outbox/inbox policies
     */
    @Bean
    @ConditionalOnMissingBean
    ForwardingCleanupWorker forwardingCleanupWorker(ForwardingCleanupPort port,
                                                    AgentBusCleanupProperties props,
                                                    ObjectProvider<AgentBusBrokerProperties> brokerProps) {
        return new ForwardingCleanupWorker(port,
                cleanupPolicy(props.outbox().retention(), props.outbox().dlqRetention(), props),
                cleanupPolicy(props.inbox().retention(), props.inbox().dlqRetention(), props),
                EpochClock.SYSTEM, resolveInstanceId(brokerProps));
    }

    /**
     * Resolve the per-process instance id: the configured {@code agent-bus.instance-id}
     * (or its random default) when the shared broker properties are assembled, else a
     * locally generated random id (bare-assembly contexts without the broker base).
     *
     * @param brokerProps the shared broker properties supplier (may yield no bean)
     * @return the per-process instance id for log attribution
     */
    private static String resolveInstanceId(ObjectProvider<AgentBusBrokerProperties> brokerProps) {
        AgentBusBrokerProperties props = brokerProps.getIfAvailable();
        return (props != null) ? props.instanceId() : AgentBusBrokerProperties.randomInstanceId();
    }

    /**
     * Dedicated cleanup-scheduler slice (pool 1, {@code bus-cleanup-} prefix) that
     * drives the cleanup ticks programmatically, isolated from every other bus
     * scheduler.
     *
     * @return the cleanup thread pool, shut down by Spring on context close
     */
    @Bean(destroyMethod = "shutdown")
    ThreadPoolTaskScheduler busCleanupTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("bus-cleanup-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(10);
        return scheduler;
    }

    /**
     * The cleanup lifecycle — schedules the worker on the dedicated slice; starts
     * last and stops first among the bus lifecycles.
     *
     * @param worker               the cleanup tick to fire periodically
     * @param props                the cleanup knobs (sweep cadence)
     * @param busCleanupTaskScheduler the dedicated cleanup thread pool
     * @return the cleanup scheduler lifecycle
     */
    @Bean
    @ConditionalOnMissingBean
    ForwardingCleanupScheduler forwardingCleanupScheduler(ForwardingCleanupWorker worker,
                                                          AgentBusCleanupProperties props,
                                                          ThreadPoolTaskScheduler busCleanupTaskScheduler) {
        return new ForwardingCleanupScheduler(worker, Duration.ofMillis(props.intervalMs()),
                busCleanupTaskScheduler);
    }

    /**
     * Build one table's cleanup policy: the table's retention pair plus the shared
     * budget knobs.
     *
     * @param retention the retention horizon for ordinary terminal rows
     * @param dlqRetention the retention horizon for DLQ / REJECTED rows
     * @param props the cleanup knobs carrying the shared budget
     * @return the cleanup policy for one table
     */
    private static CleanupPolicy cleanupPolicy(Duration retention, Duration dlqRetention,
                                               AgentBusCleanupProperties props) {
        return new CleanupPolicy(retention, dlqRetention, props.batchSize(),
                props.maxRowsPerRun(), props.maxRunMs(), props.advisoryLockEnabled());
    }
}

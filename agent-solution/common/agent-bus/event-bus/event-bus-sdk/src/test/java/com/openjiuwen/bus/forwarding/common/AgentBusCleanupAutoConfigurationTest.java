/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.common;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.bus.forwarding.runtime.ForwardingCleanupScheduler;
import com.openjiuwen.bus.forwarding.runtime.ForwardingCleanupWorker;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.sql.Connection;

import javax.sql.DataSource;

/**
 * TDD for {@link AgentBusCleanupAutoConfiguration}'s conditional wiring (the
 * {@code AgentBusReliabilityAutoConfigurationTest} harness pattern):
 * <ul>
 *   <li><b>with a {@code DataSource}</b> — the full cleanup assembly (port, worker,
 *       scheduler lifecycle, dedicated thread pool) is present;</li>
 *   <li><b>{@code agent-bus.cleanup.enabled=false}</b> — the kill-switch suppresses
 *       the whole assembly (the rollback path);</li>
 *   <li><b>{@code agent-bus.reliability.enabled=false}</b> — cleanup stops with the
 *       JDBC layer it sweeps;</li>
 *   <li><b>no {@code DataSource} bean</b> — fails fast at startup, by design (a
 *       runtime with JDBC on the classpath but no datasource is a misconfiguration;
 *       the cleanup port bean requires one).</li>
 * </ul>
 */
class AgentBusCleanupAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner();

    @Test
    void cleanup_beans_assemble_with_a_datasource() {
        runner.withConfiguration(AutoConfigurations.of(AgentBusCleanupAutoConfiguration.class))
                .withBean("dataSource", DataSource.class, AgentBusCleanupAutoConfigurationTest::stubDataSource)
                .run(context -> {
                    assertThat(context).hasSingleBean(ForwardingCleanupPort.class);
                    assertThat(context).hasSingleBean(ForwardingCleanupWorker.class);
                    assertThat(context).hasSingleBean(ForwardingCleanupScheduler.class);
                    assertThat(context).hasBean("busCleanupTaskScheduler");
                    assertThat(context).getBean("busCleanupTaskScheduler")
                            .isInstanceOf(ThreadPoolTaskScheduler.class);
                });
    }

    @Test
    void cleanup_kill_switch_suppresses_the_assembly() {
        runner.withConfiguration(AutoConfigurations.of(AgentBusCleanupAutoConfiguration.class))
                .withPropertyValues("agent-bus.cleanup.enabled=false")
                .withBean("dataSource", DataSource.class, AgentBusCleanupAutoConfigurationTest::stubDataSource)
                .run(context -> {
                    assertThat(context).doesNotHaveBean(ForwardingCleanupPort.class);
                    assertThat(context).doesNotHaveBean(ForwardingCleanupWorker.class);
                    assertThat(context).doesNotHaveBean(ForwardingCleanupScheduler.class);
                    assertThat(context).doesNotHaveBean("busCleanupTaskScheduler");
                });
    }

    @Test
    void reliability_kill_switch_suppresses_the_assembly() {
        runner.withConfiguration(AutoConfigurations.of(AgentBusCleanupAutoConfiguration.class))
                .withPropertyValues("agent-bus.reliability.enabled=false")
                .withBean("dataSource", DataSource.class, AgentBusCleanupAutoConfigurationTest::stubDataSource)
                .run(context -> {
                    assertThat(context).doesNotHaveBean(ForwardingCleanupPort.class);
                    assertThat(context).doesNotHaveBean(ForwardingCleanupWorker.class);
                    assertThat(context).doesNotHaveBean(ForwardingCleanupScheduler.class);
                });
    }

    @Test
    void no_datasource_fails_fast_by_design() {
        runner.withConfiguration(AutoConfigurations.of(AgentBusCleanupAutoConfiguration.class))
                .run(context -> assertThat(context)
                        .as("JDBC on the classpath but no DataSource bean is a misconfiguration")
                        .hasFailed());
    }

    /**
     * Stub datasource that throws on {@code getConnection} — bean creation only stores
     * it (no connection is touched at assembly time), and the default sweep interval
     * (5 minutes) means no tick fires before the runner closes the context.
     *
     * @return a datasource stub that fails on any connection attempt
     */
    private static DataSource stubDataSource() {
        return new AbstractDataSource() {
            @Override
            public Connection getConnection() {
                throw new UnsupportedOperationException("test stub — no real DB");
            }

            @Override
            public Connection getConnection(String username, String password) {
                throw new UnsupportedOperationException("test stub — no real DB");
            }
        };
    }
}

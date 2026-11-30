/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Unit test for {@link AgentBusCleanupProperties}: the record's compact constructor
 * supplies defaults for every absent/non-positive component (Spring Boot constructor
 * binding passes null for absent YAML keys), and kebab-case binding reaches the
 * nested outbox/inbox records.
 */
class AgentBusCleanupPropertiesTest {
    @Test
    void empty_binding_yields_documented_defaults() {
        AgentBusCleanupProperties props =
                new AgentBusCleanupProperties(null, null, null, null, null, null, null);

        assertThat(props.intervalMs()).isEqualTo(300_000L);
        assertThat(props.batchSize()).isEqualTo(500);
        assertThat(props.maxRowsPerRun()).isEqualTo(50_000);
        assertThat(props.maxRunMs()).isEqualTo(30_000L);
        assertThat(props.advisoryLockEnabled()).isTrue();
        assertThat(props.outbox().retention()).isEqualTo(Duration.ofDays(7));
        assertThat(props.outbox().dlqRetention()).isEqualTo(Duration.ofDays(30));
        assertThat(props.inbox().retention()).isEqualTo(Duration.ofDays(7));
        assertThat(props.inbox().dlqRetention()).isEqualTo(Duration.ofDays(30));
    }

    @Test
    void non_positive_values_fall_back_to_defaults() {
        AgentBusCleanupProperties props = new AgentBusCleanupProperties(0L, 0, -5, 0L, null,
                new AgentBusCleanupProperties.Outbox(null, null), null);

        assertThat(props.intervalMs()).isEqualTo(300_000L);
        assertThat(props.batchSize()).isEqualTo(500);
        assertThat(props.maxRowsPerRun()).isEqualTo(50_000);
        assertThat(props.maxRunMs()).isEqualTo(30_000L);
        assertThat(props.advisoryLockEnabled()).isTrue();
        assertThat(props.outbox().retention()).isEqualTo(Duration.ofDays(7));
        assertThat(props.outbox().dlqRetention()).isEqualTo(Duration.ofDays(30));
        assertThat(props.inbox().retention()).isEqualTo(Duration.ofDays(7));
        assertThat(props.inbox().dlqRetention()).isEqualTo(Duration.ofDays(30));
    }

    @Test
    void binder_maps_kebab_case_and_nested_records() {
        Map<String, Object> source = new HashMap<>();
        source.put("agent-bus.cleanup.interval-ms", "60000");
        source.put("agent-bus.cleanup.batch-size", "25");
        source.put("agent-bus.cleanup.max-rows-per-run", "100");
        source.put("agent-bus.cleanup.max-run-ms", "5000");
        source.put("agent-bus.cleanup.advisory-lock-enabled", "false");
        source.put("agent-bus.cleanup.outbox.retention", "2d");
        source.put("agent-bus.cleanup.outbox.dlq-retention", "3d");
        source.put("agent-bus.cleanup.inbox.retention", "1d");

        AgentBusCleanupProperties props = new Binder(new MapConfigurationPropertySource(source))
                .bind("agent-bus.cleanup", Bindable.of(AgentBusCleanupProperties.class)).get();

        assertThat(props.intervalMs()).isEqualTo(60_000L);
        assertThat(props.batchSize()).isEqualTo(25);
        assertThat(props.maxRowsPerRun()).isEqualTo(100);
        assertThat(props.maxRunMs()).isEqualTo(5_000L);
        assertThat(props.advisoryLockEnabled()).isFalse();
        assertThat(props.outbox().retention()).isEqualTo(Duration.ofDays(2));
        assertThat(props.outbox().dlqRetention()).isEqualTo(Duration.ofDays(3));
        assertThat(props.inbox().retention()).isEqualTo(Duration.ofDays(1));
        assertThat(props.inbox().dlqRetention())
                .as("unset nested value falls back to its default").isEqualTo(Duration.ofDays(30));
    }
}

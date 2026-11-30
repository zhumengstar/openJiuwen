/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.autoconfigure;

import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentInstanceManager;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.ConcurrencyProperties;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.TaskAdmissionControl;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.TaskQuotaTracker;
import com.openjiuwen.service.app.hosting.HostedRuntimeAssembler;
import com.openjiuwen.service.spec.concurrency.ActiveTaskInfo;
import com.openjiuwen.service.spec.concurrency.ActiveTaskQuery;
import com.openjiuwen.service.spec.concurrency.ConcurrencyLoadSnapshot;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionListener;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;

import org.a2aproject.sdk.server.tasks.TaskStore;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Lazy;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Auto-configuration for DFX-002 runtime concurrency and throttling.
 *
 * <p>Registers admission gate, quota tracker, and agent instance manager
 * beans. When this configuration is excluded (or the ext module is absent),
 * all concurrency beans are absent and the runtime degrades to unlimited
 * concurrency (max=-1).
 *
 * @since 0.1.2
 */
@AutoConfiguration
@EnableConfigurationProperties(ConcurrencyProperties.class)
public class ConcurrencyAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(TaskAdmissionGate.class)
    TaskAdmissionControl taskAdmissionControl(ConcurrencyProperties props) {
        int maxConcurrentTasks = props.getMaxConcurrentTasks();
        if (maxConcurrentTasks < -1) {
            throw new IllegalStateException(String.format(Locale.ROOT,
                    "Invalid openjiuwen.service.concurrency.max-concurrent-tasks=%d; "
                            + "expected -1 (unlimited), 0 (zero capacity), or a positive limit.",
                    maxConcurrentTasks));
        }
        return new TaskAdmissionControl(maxConcurrentTasks);
    }

    @Bean
    @ConditionalOnMissingBean({ActiveTaskQuery.class, HostedAgentDefinitions.class})
    TaskQuotaTracker taskQuotaTracker(TaskAdmissionGate admissionGate) {
        return new TaskQuotaTracker(admissionGate);
    }

    @Bean
    @ConditionalOnBean(AgentFactory.class)
    @ConditionalOnMissingBean({AgentInstanceManager.class, HostedAgentDefinitions.class})
    AgentInstanceManager agentInstanceManager(@Lazy AgentFactory factory) {
        return new AgentInstanceManager(factory);
    }

    @Bean
    @ConditionalOnBean(HostedAgentDefinitions.class)
    HostedTrackers hostedTrackers(TaskAdmissionGate admissionGate) {
        return new HostedTrackers(admissionGate);
    }

    @Bean
    @ConditionalOnBean(HostedAgentDefinitions.class)
    @ConditionalOnMissingBean(ActiveTaskQuery.class)
    ActiveTaskQuery hostedActiveTaskQuery(HostedTrackers trackers) {
        return new ActiveTaskQuery() {
            @Override
            public ConcurrencyLoadSnapshot snapshot() {
                return trackers.snapshot();
            }

            @Override
            public Optional<ConcurrencyLoadSnapshot> snapshot(String agentId) {
                return trackers.snapshot(agentId);
            }
        };
    }

    /**
     * Local listeners retain original IDs; the process snapshot reads the shared gate only once.
     */
    static final class HostedTrackers implements HostedRuntimeAssembler.Extension {
        private final TaskAdmissionGate gate;

        private final Map<String, TaskQuotaTracker> trackers = new ConcurrentHashMap<>();

        HostedTrackers(TaskAdmissionGate gate) {
            this.gate = gate;
        }

        @Override
        public TaskStore decorateTaskStore(HostedRuntimeAssembler.Assembly assembly, TaskStore store) {
            var tracker = new TaskQuotaTracker(gate);
            assembly.bind(TaskAdmissionListener.class, tracker);
            String agentId = assembly.agentId();
            if (trackers.putIfAbsent(agentId, tracker) != null) {
                throw new IllegalStateException("Hosted active-task tracker already exists: " + agentId);
            }
            assembly.onClose(() -> trackers.remove(agentId, tracker));
            return store;
        }

        ConcurrencyLoadSnapshot snapshot() {
            List<ActiveTaskInfo> tasks = new ArrayList<>();
            for (TaskQuotaTracker tracker : trackers.values()) {
                tasks.addAll(tracker.snapshot().getTasks());
            }
            return new ConcurrencyLoadSnapshot(gate.limit(), gate.currentCount(), tasks);
        }

        Optional<ConcurrencyLoadSnapshot> snapshot(String agentId) {
            TaskQuotaTracker tracker = trackers.get(agentId);
            if (tracker == null) {
                return Optional.empty();
            }
            List<ActiveTaskInfo> tasks = tracker.snapshot().getTasks();
            return Optional.of(new ConcurrencyLoadSnapshot(gate.limit(), tasks.size(), tasks));
        }
    }
}

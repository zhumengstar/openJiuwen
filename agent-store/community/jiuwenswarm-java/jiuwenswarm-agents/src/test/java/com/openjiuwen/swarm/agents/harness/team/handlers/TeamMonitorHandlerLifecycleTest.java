/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team.handlers;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agentteams.monitor.MonitorEvent;
import com.openjiuwen.agentteams.monitor.TeamMonitor;

import org.junit.jupiter.api.Test;

import java.util.List;

class TeamMonitorHandlerLifecycleTest {
    @Test
    void delegatesLifecycleToAgentCoreMonitor() {
        RecordingTeamMonitor monitor = new RecordingTeamMonitor();
        TeamMonitorHandler handler = new TeamMonitorHandler(monitor, "session-1");

        handler.start();
        handler.stop();

        assertThat(monitor.started).isTrue();
        assertThat(monitor.stopped).isTrue();
        assertThat(handler.isRunning()).isFalse();
    }

    private static final class RecordingTeamMonitor extends TeamMonitor {
        private boolean started;
        private boolean stopped;

        private RecordingTeamMonitor() {
            super(null);
        }

        @Override
        public void start() {
            started = true;
        }

        @Override
        public void stop() {
            stopped = true;
        }

        @Override
        public Iterable<MonitorEvent> events() {
            return List.of();
        }
    }
}

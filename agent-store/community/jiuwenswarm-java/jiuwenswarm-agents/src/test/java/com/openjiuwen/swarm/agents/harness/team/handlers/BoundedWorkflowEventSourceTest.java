/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team.handlers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.agents.harness.team.handlers.WorkflowState.WorkflowProgress;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

class BoundedWorkflowEventSourceTest {
    @Test
    void boundsProducerBacklogAndTerminatesIteratorOnStop() {
        BoundedWorkflowEventSource source = new BoundedWorkflowEventSource(2);
        source.start();
        WorkflowProgress first = progress("first");
        WorkflowProgress second = progress("second");
        WorkflowProgress third = progress("third");
        source.publish(first);
        source.publish(second);
        source.publish(third);
        source.stop();

        Iterator<WorkflowProgress> events = source.events().iterator();
        List<WorkflowProgress> observed = new ArrayList<>();
        events.forEachRemaining(observed::add);
        assertThat(observed).containsExactly(third);
        assertThatThrownBy(() -> source.publish(progress("late")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not active");
    }

    private static WorkflowProgress progress(String runId) {
        WorkflowProgress progress = new WorkflowProgress();
        progress.setRunId(runId);
        progress.setKind("workflow_started");
        return progress;
    }
}

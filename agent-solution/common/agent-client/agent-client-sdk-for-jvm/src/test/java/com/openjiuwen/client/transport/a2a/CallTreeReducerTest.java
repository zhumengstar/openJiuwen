/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.transport.a2a;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.client.api.InvocationMode;
import com.openjiuwen.client.api.calltree.CallTreeNode;
import com.openjiuwen.client.api.calltree.CallTreeDiagnostic;
import com.openjiuwen.client.api.calltree.CallTreeSnapshot;
import com.openjiuwen.client.api.calltree.Completeness;
import com.openjiuwen.client.api.calltree.PartSnapshot;
import com.openjiuwen.client.api.calltree.TextPartSnapshot;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Test for CallTreeReducerTest.
 *
 * @since 2026-07-27
 */
@Tag("smoke")
class CallTreeReducerTest {
    @Test
    void replaysOutputAndChildEdgeWhenParentsArriveLater() {
        CallTreeReducer reducer = new CallTreeReducer(InvocationMode.STREAMING);
        reducer.bindRoot("root");

        reducer.accept(output("c-output", "agent-c", "task-c", "C first"));
        reducer.accept(delegation("b-to-c", "agent-b", "task-b", "agent-c", "task-c"));
        reducer.accept(delegation("root-to-b", "agent-a", "root", "agent-b", "task-b"));

        CallTreeSnapshot tree = reducer.current().orElseThrow();
        CallTreeNode child = tree.root().children().get(0).children().get(0);
        assertEquals("task-c", child.key().taskId());
        if (child.artifacts().get(0).parts().get(0) instanceof TextPartSnapshot textPart) {
            assertEquals("C first", textPart.text());
        }
        assertEquals(Completeness.LIVE, tree.completeness());
    }

    @Test
    void keepsFirstArtifactOwnerAndDegradesOnCrossNodeConflict() {
        CallTreeReducer reducer = twoChildren();
        reducer.accept(output("shared", "agent-b1", "task-b1", "owner"));
        reducer.accept(output("shared", "agent-b2", "task-b2", "conflict"));

        CallTreeSnapshot tree = reducer.current().orElseThrow();
        assertEquals(Completeness.DEGRADED, tree.completeness());
        assertEquals(CallTreeDiagnostic.ARTIFACT_ID_CONFLICT, tree.diagnostics().get(0).code());
        assertEquals(1, tree.root().children().get(0).artifacts().size());
        assertTrue(tree.root().children().get(1).artifacts().isEmpty());
    }

    @Test
    void orphanFrameKeepsFirstArtifactOwnership() {
        CallTreeReducer reducer = twoChildren();
        reducer.accept(output("shared", "agent-c", "task-c", "orphan owner"));
        reducer.accept(output("shared", "agent-b1", "task-b1", "later conflict"));
        reducer.accept(delegation("b2-to-c", "agent-b2", "task-b2", "agent-c", "task-c"));

        CallTreeSnapshot tree = reducer.current().orElseThrow();
        assertEquals(Completeness.DEGRADED, tree.completeness());
        assertTrue(tree.root().children().get(0).artifacts().isEmpty());
        CallTreeNode child = tree.root().children().get(1).children().get(0);
        if (child.artifacts().get(0).parts().get(0) instanceof TextPartSnapshot textPart) {
            assertEquals("orphan owner", textPart.text());
        }
    }

    @Test
    void truncatesOversizedArtifactOnUtf8BoundaryAndDegradesOnlyTree() {
        CallTreeReducer reducer = new CallTreeReducer(InvocationMode.STREAMING);
        reducer.bindRoot("root");
        String oversized = "\u4e2d".repeat(800_000);

        reducer.accept(rootOutput("large", oversized));

        CallTreeSnapshot tree = reducer.current().orElseThrow();
        PartSnapshot part = tree.root().artifacts().get(0).parts().get(0);
        String retained = part instanceof TextPartSnapshot textPart ? textPart.text() : "";
        assertEquals(Completeness.DEGRADED, tree.completeness());
        assertTrue(retained.getBytes(StandardCharsets.UTF_8).length <= 2 * 1024 * 1024);
        assertTrue(oversized.startsWith(retained));
    }

    @Test
    void unresolvedOrphanDegradesFinalSnapshot() {
        CallTreeReducer reducer = new CallTreeReducer(InvocationMode.STREAMING);
        reducer.bindRoot("root");
        reducer.accept(output("orphan", "agent-missing", "task-missing", "unassigned"));

        reducer.close();

        assertEquals(Completeness.DEGRADED, reducer.current().orElseThrow().completeness());
    }

    @Test
    void statusWithoutStateProducesAgentEventDiagnostic() {
        CallTreeReducer reducer = new CallTreeReducer(InvocationMode.STREAMING);
        reducer.bindRoot("root");
        reducer.accept(artifact("bad-status", "", new AgentEvent("status",
                new AgentEvent.AgentRef("agent-a", "root"), null, null)));

        CallTreeSnapshot tree = reducer.current().orElseThrow();
        assertEquals(Completeness.DEGRADED, tree.completeness());
        assertEquals(CallTreeDiagnostic.AGENT_EVENT_INVALID, tree.diagnostics().get(0).code());
    }

    @Test
    void tracksActiveSiblingSpeakersAndLastObservedAlias() {
        CallTreeReducer reducer = twoChildren();
        reducer.accept(output("b1-out", "agent-b1", "task-b1", "b1"));
        reducer.accept(output("b2-out", "agent-b2", "task-b2", "b2"));

        CallTreeSnapshot tree = reducer.current().orElseThrow();
        assertEquals(2, tree.activeSpeakers().size());
        assertTrue(tree.activeSpeakers().stream().anyMatch(key -> "task-b1".equals(key.taskId())));
        assertTrue(tree.activeSpeakers().stream().anyMatch(key -> "task-b2".equals(key.taskId())));
        assertEquals("task-b2", tree.lastObservedSpeaker().taskId());
        assertEquals(tree.lastObservedSpeaker(), tree.currentSpeaker());

        reducer.accept(status("b1-input", "agent-b1", "task-b1", "input_required"));

        CallTreeSnapshot afterInput = reducer.current().orElseThrow();
        assertEquals(1, afterInput.activeSpeakers().size());
        assertEquals("task-b2", afterInput.activeSpeakers().iterator().next().taskId());
    }

    @Test
    void recordsSpeakingHierarchyViolationWithoutDroppingOutput() {
        CallTreeReducer reducer = new CallTreeReducer(InvocationMode.STREAMING);
        reducer.bindRoot("root");
        reducer.accept(delegation("root-to-b", "agent-a", "root", "agent-b", "task-b"));
        reducer.accept(output("b-out", "agent-b", "task-b", "child"));
        reducer.accept(rootOutput("root-out", "root"));

        CallTreeSnapshot tree = reducer.current().orElseThrow();
        assertTrue(tree.diagnostics().stream()
                .anyMatch(diagnostic -> CallTreeDiagnostic.SPEAKING_HIERARCHY_VIOLATION.equals(diagnostic.code())));
        assertFalse(tree.root().artifacts().isEmpty());
        assertFalse(tree.root().children().get(0).artifacts().isEmpty());
    }

    @Test
    void repeatedInputDoesNotIncreaseRevision() {
        CallTreeReducer reducer = twoChildren();
        long revision = reducer.current().orElseThrow().revision();

        reducer.accept(delegation("d2", "agent-a", "root", "agent-b2", "task-b2"));

        assertEquals(revision, reducer.current().orElseThrow().revision());
    }

    @Test
    void recoveryAlwaysPublishesPartialAndIsIdempotent() {
        CallTreeReducer reducer = new CallTreeReducer(InvocationMode.STREAMING);
        reducer.bindRoot("root");

        reducer.markPartialRecovery();

        CallTreeSnapshot recovered = reducer.current().orElseThrow();
        long revision = recovered.revision();
        assertEquals(Completeness.PARTIAL, recovered.completeness());
        assertTrue(recovered.diagnostics().stream()
                .anyMatch(diagnostic -> CallTreeDiagnostic.RECOVERY_GAP_POSSIBLE.equals(diagnostic.code())));

        reducer.markPartialRecovery();

        assertEquals(revision, reducer.current().orElseThrow().revision());
    }

    private static CallTreeReducer twoChildren() {
        CallTreeReducer reducer = new CallTreeReducer(InvocationMode.STREAMING);
        reducer.bindRoot("root");
        reducer.accept(delegation("d1", "agent-a", "root", "agent-b1", "task-b1"));
        reducer.accept(delegation("d2", "agent-a", "root", "agent-b2", "task-b2"));
        return reducer;
    }

    private static ProtocolArtifact delegation(String artifactId, String sourceAgent, String sourceTask,
            String targetAgent, String targetTask) {
        return artifact(artifactId, "delegate", new AgentEvent("delegation",
                new AgentEvent.AgentRef(sourceAgent, sourceTask),
                new AgentEvent.AgentRef(targetAgent, targetTask), null));
    }

    private static ProtocolArtifact output(String artifactId, String agentId, String taskId, String text) {
        return artifact(artifactId, text, new AgentEvent("output",
                new AgentEvent.AgentRef(agentId, taskId), null, null));
    }

    private static ProtocolArtifact status(String artifactId, String agentId, String taskId, String state) {
        return artifact(artifactId, "", new AgentEvent("status",
                new AgentEvent.AgentRef(agentId, taskId), null, state));
    }

    private static ProtocolArtifact rootOutput(String artifactId, String text) {
        return new ProtocolArtifact(artifactId, List.of(new ProtocolPart.Text(text)), false,
                true, null, false, false);
    }

    private static ProtocolArtifact artifact(String artifactId, String text, AgentEvent event) {
        return new ProtocolArtifact(artifactId, List.of(new ProtocolPart.Text(text)), false,
                true, event, true, false);
    }
}

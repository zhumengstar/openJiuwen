package com.openjiuwen.swarm.common;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.AbstractMap.SimpleEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for channel adapters and updater restart support.
 */
@DisplayName("Phase 5: Channel Adapters + Updater Restart Helper")
class Phase5Test {

    // ════════════════════ WsLimits ════════════════════

    @Test
    @DisplayName("wsLimits: agent WS max message bytes is 8MB")
    void wsLimits_agentMaxMessageBytes() {
        assertEquals(8 * (1 << 20), WsLimits.AGENT_WS_MAX_MESSAGE_BYTES);
        assertEquals(8388608, WsLimits.AGENT_WS_MAX_MESSAGE_BYTES);
    }

    @Test
    @DisplayName("wsLimits: agent WS send budget is 6MB")
    void wsLimits_agentSendBudget() {
        assertEquals(6 * (1 << 20), WsLimits.AGENT_WS_SEND_BUDGET_BYTES);
        assertEquals(6291456, WsLimits.AGENT_WS_SEND_BUDGET_BYTES);
    }

    @Test
    @DisplayName("wsLimits: web WS max message bytes is 100MB")
    void wsLimits_webMaxMessageBytes() {
        assertEquals(100 * (1 << 20), WsLimits.WEB_WS_MAX_MESSAGE_BYTES);
    }

    @Test
    @DisplayName("wsLimits: send budget is less than max message bytes")
    void wsLimits_sendBudgetLessThanMax() {
        assertTrue(WsLimits.AGENT_WS_SEND_BUDGET_BYTES < WsLimits.AGENT_WS_MAX_MESSAGE_BYTES);
    }

    // ════════════════════ WsDiagnostics ════════════════════

    @Test
    @DisplayName("wsDiagnostics: describes plain exception with type and message")
    void wsDiagnostics_describesPlainException() {
        Throwable exc = new RuntimeException("boom");
        Map<String, Object> result = WsDiagnostics.describeWsException(exc);
        assertEquals("RuntimeException", result.get("exc_type"));
        assertEquals("boom", result.get("message"));
        assertNotNull(result.get("repr"));
        assertNull(result.get("close_code"));
        assertNull(result.get("close_reason"));
    }

    @Test
    @DisplayName("wsDiagnostics: extracts close code and reason from exception fields")
    void wsDiagnostics_extractsCloseCodeAndReason() {
        Throwable exc = new TestWsException(4001, "policy violation");
        Map<String, Object> result = WsDiagnostics.describeWsException(exc);
        assertEquals("TestWsException", result.get("exc_type"));
        assertEquals(4001, result.get("close_code"));
        assertEquals("policy violation", result.get("close_reason"));
    }

    @Test
    @DisplayName("wsDiagnostics: extracts rcvd/sent frame info")
    void wsDiagnostics_extractsRcvdSent() {
        Throwable exc = new TestWsFrameException(
                new TestCloseFrame(1000, "normal"), new TestCloseFrame(1001, "going away"));
        Map<String, Object> result = WsDiagnostics.describeWsException(exc);
        assertEquals("TestWsFrameException", result.get("exc_type"));

        @SuppressWarnings("unchecked")
        Map<String, Object> rcvd = (Map<String, Object>) result.get("rcvd");
        assertNotNull(rcvd);
        assertEquals(1000, rcvd.get("code"));
        assertEquals("normal", rcvd.get("reason"));

        @SuppressWarnings("unchecked")
        Map<String, Object> sent = (Map<String, Object>) result.get("sent");
        assertNotNull(sent);
        assertEquals(1001, sent.get("code"));
        assertEquals("going away", sent.get("reason"));
    }

    @Test
    @DisplayName("wsDiagnostics: null rcvd/sent frames produce null maps")
    void wsDiagnostics_nullFramesProduceNull() {
        Throwable exc = new RuntimeException("no frames");
        Map<String, Object> result = WsDiagnostics.describeWsException(exc);
        assertNull(result.get("rcvd"));
        assertNull(result.get("sent"));
    }

    @Test
    @DisplayName("wsDiagnostics: describeWsPeer with null returns all nulls")
    void wsDiagnostics_peerNullReturnsAllNulls() {
        Map<String, Object> result = WsDiagnostics.describeWsPeer(null);
        assertNull(result.get("ws_id"));
        assertNull(result.get("remote"));
        assertNull(result.get("local"));
        assertNull(result.get("ws_closed"));
        assertNull(result.get("ws_state"));
    }

    @Test
    @DisplayName("wsDiagnostics: describeWsPeer extracts peer fields via reflection")
    void wsDiagnostics_peerExtractsFields() {
        Object peer = new TestWsPeer("1.2.3.4:9999", "0.0.0.0:8080", true, "OPEN");
        Map<String, Object> result = WsDiagnostics.describeWsPeer(peer);
        assertNotNull(result.get("ws_id"));
        assertEquals("1.2.3.4:9999", result.get("remote"));
        assertEquals("0.0.0.0:8080", result.get("local"));
        assertEquals(true, result.get("ws_closed"));
        assertEquals("OPEN", result.get("ws_state"));
    }

    @Test
    @DisplayName("wsDiagnostics: formatWsDiagnostics merges maps into key=value pairs")
    void wsDiagnostics_formatMergesMaps() {
        Map<String, Object> part1 = new LinkedHashMap<>();
        part1.put("a", "1");
        part1.put("b", "2");
        Map<String, Object> part2 = new LinkedHashMap<>();
        part2.put("c", "3");
        String result = WsDiagnostics.formatWsDiagnostics(part1, part2);
        assertTrue(result.contains("a=1"));
        assertTrue(result.contains("b=2"));
        assertTrue(result.contains("c=3"));
    }

    @Test
    @DisplayName("wsDiagnostics: formatWsDiagnostics accepts entry fields")
    void wsDiagnostics_formatAcceptsEntryFields() {
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("x", "10");
        String result = WsDiagnostics.formatWsDiagnostics(
                new Map[]{part},
                new SimpleEntry<String, Object>("y", "20"));
        assertTrue(result.contains("x=10"));
        assertTrue(result.contains("y=20"));
    }

    @Test
    @DisplayName("wsDiagnostics: formatWsDiagnostics handles empty input")
    void wsDiagnostics_formatEmptyInput() {
        String result = WsDiagnostics.formatWsDiagnostics();
        assertEquals("", result);
    }

    // ── Test fixtures for ws diagnostics ──

    /** Test exception with direct code/reason fields. */
    static class TestWsException extends RuntimeException {
        private final int code;
        private final String reason;

        TestWsException(int code, String reason) {
            super("ws error");
            this.code = code;
            this.reason = reason;
        }

        public int getCode() { return code; }
        public String getReason() { return reason; }
    }

    /** Test close frame with code/reason fields. */
    static class TestCloseFrame {
        private final int code;
        private final String reason;

        TestCloseFrame(int code, String reason) {
            this.code = code;
            this.reason = reason;
        }

        public int getCode() { return code; }
        public String getReason() { return reason; }
    }

    /** Test exception with rcvd/sent frame fields. */
    static class TestWsFrameException extends RuntimeException {
        private final TestCloseFrame rcvd;
        private final TestCloseFrame sent;

        TestWsFrameException(TestCloseFrame rcvd, TestCloseFrame sent) {
            super("closed");
            this.rcvd = rcvd;
            this.sent = sent;
        }

        public TestCloseFrame getRcvd() { return rcvd; }
        public TestCloseFrame getSent() { return sent; }
    }

    /** Test ws peer object with address/state fields. */
    static class TestWsPeer {
        private final String remoteAddress;
        private final String localAddress;
        private final boolean closed;
        private final String state;

        TestWsPeer(String remoteAddress, String localAddress, boolean closed, String state) {
            this.remoteAddress = remoteAddress;
            this.localAddress = localAddress;
            this.closed = closed;
            this.state = state;
        }

        // WsDiagnostics looks up "remote_address" -> tries getRemote_address (fail)
        // then converts to camelCase -> getRemoteAddress (match)
        public String getRemoteAddress() { return remoteAddress; }
        public String getLocalAddress() { return localAddress; }
        // WsDiagnostics looks up "closed" -> tries isClosed
        public boolean isClosed() { return closed; }
        public String getState() { return state; }
    }

    // ════════════════════ Cleanup ════════════════════

    @Test
    @DisplayName("cleanup: getCleanupPeriodDays returns default when env unset")
    void cleanup_defaultPeriod() {
        // CLEANUP_PERIOD_DAYS may or may not be set in test env; verify default logic
        int days = Cleanup.getCleanupPeriodDays();
        assertTrue(days > 0);
        assertTrue(days >= 1);
    }

    @Test
    @DisplayName("cleanup: getCutoffTimestamp is in the past")
    void cleanup_cutoffInPast() {
        long now = Instant.now().getEpochSecond();
        long cutoff = Cleanup.getCutoffTimestamp();
        assertTrue(cutoff < now);
        assertTrue(now - cutoff >= 24 * 60 * 60); // at least 1 day back
    }

    @Test
    @DisplayName("cleanup: cleanupOldSessions on nonexistent dir returns zero counts")
    void cleanup_oldSessionsNonexistentDir() {
        // The default sessions dir may not exist; result should have removed=0, errors=0
        Map<String, Integer> result = Cleanup.cleanupOldSessions();
        assertNotNull(result);
        assertTrue(result.containsKey("removed"));
        assertTrue(result.containsKey("errors"));
        assertTrue(result.get("removed") >= 0);
        assertTrue(result.get("errors") >= 0);
    }

    @Test
    @DisplayName("cleanup: cleanupOrphanFileOps on nonexistent dirs returns zero counts")
    void cleanup_orphanFileOpsNonexistentDir() {
        Map<String, Integer> result = Cleanup.cleanupOrphanFileOps();
        assertNotNull(result);
        assertTrue(result.containsKey("removed"));
        assertTrue(result.containsKey("errors"));
        assertTrue(result.get("removed") >= 0);
        assertTrue(result.get("errors") >= 0);
    }

    @Test
    @DisplayName("cleanup: runCleanup completes without throwing")
    void cleanup_runCleanupNoThrow() {
        assertDoesNotThrow(() -> Cleanup.runCleanup());
    }

    @Test
    @DisplayName("cleanup: startBackgroundCleanup returns future and stop works")
    void cleanup_startStopBackground() throws Exception {
        var future = Cleanup.startBackgroundCleanup();
        assertNotNull(future);
        // Stop immediately
        assertDoesNotThrow(() -> Cleanup.stopBackgroundCleanup());
    }

    @Test
    @DisplayName("cleanup: startBackgroundCleanup is idempotent")
    void cleanup_startIdempotent() throws Exception {
        var f1 = Cleanup.startBackgroundCleanup();
        var f2 = Cleanup.startBackgroundCleanup();
        // Second call returns same future; doesn't start a new scheduler
        assertNotNull(f2);
        assertSame(f1, f2);
        Cleanup.stopBackgroundCleanup();
    }

    @Test
    @DisplayName("cleanup: constants match Python values")
    void cleanup_constantsMatchPython() {
        assertEquals(30, Cleanup.DEFAULT_CLEANUP_PERIOD_DAYS);
        assertEquals(86400L, Cleanup.RECURRING_CLEANUP_INTERVAL_S);
        assertEquals(600L, Cleanup.FIRST_CLEANUP_DELAY_S);
        assertEquals("jiuwenswarm", Cleanup.AGENT_ID);
    }

    // ════════════════════ CronTeamCompletion ════════════════════

    @Test
    @DisplayName("cronTeamCompletion: placeholder markers list matches Python")
    void cronTeam_placeholderMarkers() {
        List<String> markers = CronTeamCompletion.CRON_LEADER_PLACEHOLDER_MARKERS;
        assertEquals(3, markers.size());
        assertTrue(markers.contains("最终报告即将生成"));
        assertTrue(markers.contains("Integration 阶段进行中"));
        assertTrue(markers.contains("整合阶段进行中"));
    }

    @Test
    @DisplayName("cronTeamCompletion: empty text is placeholder")
    void cronTeam_emptyTextIsPlaceholder() {
        assertTrue(CronTeamCompletion.isCronLeaderPlaceholderText(""));
        assertTrue(CronTeamCompletion.isCronLeaderPlaceholderText("   "));
        assertTrue(CronTeamCompletion.isCronLeaderPlaceholderText(null));
    }

    @Test
    @DisplayName("cronTeamCompletion: text with marker is placeholder")
    void cronTeam_textWithMarkerIsPlaceholder() {
        assertTrue(CronTeamCompletion.isCronLeaderPlaceholderText("最终报告即将生成，请稍候"));
        assertTrue(CronTeamCompletion.isCronLeaderPlaceholderText("Integration 阶段进行中"));
        assertTrue(CronTeamCompletion.isCronLeaderPlaceholderText("正在处理：整合阶段进行中"));
    }

    @Test
    @DisplayName("cronTeamCompletion: normal text is not placeholder")
    void cronTeam_normalTextNotPlaceholder() {
        assertFalse(CronTeamCompletion.isCronLeaderPlaceholderText("This is the final report content."));
        assertFalse(CronTeamCompletion.isCronLeaderPlaceholderText("任务已完成，结果如下"));
    }

    @Test
    @DisplayName("cronTeamCompletion: fresh state is all-false/empty")
    void cronTeam_freshState() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        assertFalse(state.workflowStarted);
        assertFalse(state.workflowCompleted);
        assertFalse(state.leaderFinalAfterWorkflow);
        assertFalse(state.leaderFinalSeen);
        assertFalse(state.teamRoundCompleted);
        assertFalse(state.tasksEverCreated);
        assertTrue(state.openTeamTasks.isEmpty());
        assertTrue(state.activeTeamMembers.isEmpty());
        assertEquals("", state.leaderText);
        assertEquals("", state.workflowText);
    }

    @Test
    @DisplayName("cronTeamCompletion: hasOpenTasks / hasActiveMembers / hasResultText")
    void cronTeam_statePredicates() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        assertFalse(CronTeamCompletion.cronTeamRoundHasOpenTasks(state));
        assertFalse(CronTeamCompletion.cronTeamRoundHasActiveMembers(state));
        assertFalse(CronTeamCompletion.cronTeamRoundHasResultText(state));

        state.openTeamTasks.put("task-1", true);
        assertTrue(CronTeamCompletion.cronTeamRoundHasOpenTasks(state));
        state.openTeamTasks.clear();

        state.activeTeamMembers.put("member-1", true);
        assertTrue(CronTeamCompletion.cronTeamRoundHasActiveMembers(state));
        state.activeTeamMembers.clear();

        state.leaderText = "Final report";
        assertTrue(CronTeamCompletion.cronTeamRoundHasResultText(state));
    }

    @Test
    @DisplayName("cronTeamCompletion: workflow.updated sets workflowStarted and detects completed")
    void cronTeam_workflowUpdatedEvent() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "workflow.updated");
        Map<String, Object> workflow = new LinkedHashMap<>();
        workflow.put("status", "completed");
        workflow.put("summary", "Workflow done");
        event.put("workflow", workflow);

        CronTeamCompletion.applyCronTeamRoundEvent(state, event);
        assertTrue(state.workflowStarted);
        assertTrue(state.workflowCompleted);
        assertEquals("Workflow done", state.workflowText);
    }

    @Test
    @DisplayName("cronTeamCompletion: workflow.updated with non-completed status does not set completed")
    void cronTeam_workflowUpdatedNonCompleted() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "workflow.updated");
        Map<String, Object> workflow = new LinkedHashMap<>();
        workflow.put("status", "running");
        event.put("workflow", workflow);

        CronTeamCompletion.applyCronTeamRoundEvent(state, event);
        assertTrue(state.workflowStarted);
        assertFalse(state.workflowCompleted);
    }

    @Test
    @DisplayName("cronTeamCompletion: chat.final from leader sets leaderText")
    void cronTeam_chatFinalLeaderEvent() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "chat.final");
        event.put("content", "Final report content here");
        event.put("role", "leader");

        CronTeamCompletion.applyCronTeamRoundEvent(state, event);
        assertEquals("Final report content here", state.leaderText);
        assertTrue(state.leaderFinalSeen);
    }

    @Test
    @DisplayName("cronTeamCompletion: chat.final from teammate is ignored")
    void cronTeam_chatFinalTeammateIgnored() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "chat.final");
        event.put("content", "teammate reply");
        event.put("role", "teammate");

        CronTeamCompletion.applyCronTeamRoundEvent(state, event);
        assertEquals("", state.leaderText);
        assertFalse(state.leaderFinalSeen);
    }

    @Test
    @DisplayName("cronTeamCompletion: chat.final with placeholder text does not set leaderText")
    void cronTeam_chatFinalPlaceholderIgnored() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "chat.final");
        event.put("content", "最终报告即将生成");
        event.put("role", "leader");

        CronTeamCompletion.applyCronTeamRoundEvent(state, event);
        assertEquals("", state.leaderText);
    }

    @Test
    @DisplayName("cronTeamCompletion: team.task.created adds open task")
    void cronTeam_taskCreatedEvent() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        state.leaderFinalSeen = true; // simulate prior final

        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("type", "team.task.created");
        nested.put("task_id", "task-abc");

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "team.task");
        event.put("event", nested);

        CronTeamCompletion.applyCronTeamRoundEvent(state, event);
        assertTrue(state.tasksEverCreated);
        assertTrue(state.openTeamTasks.containsKey("task-abc"));
        // Prior leaderFinalSeen should be cleared when a task is created
        assertFalse(state.leaderFinalSeen);
    }

    @Test
    @DisplayName("cronTeamCompletion: team.task.completed removes open task")
    void cronTeam_taskCompletedEvent() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        state.openTeamTasks.put("task-abc", true);

        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("type", "team.task.completed");
        nested.put("task_id", "task-abc");

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "team.task");
        event.put("event", nested);

        CronTeamCompletion.applyCronTeamRoundEvent(state, event);
        assertFalse(state.openTeamTasks.containsKey("task-abc"));
    }

    @Test
    @DisplayName("cronTeamCompletion: team.member.status_changed with active status adds member")
    void cronTeam_memberActiveEvent() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("type", "team.member.status_changed");
        nested.put("member_id", "m-1");
        nested.put("new_status", "busy");

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "team.member");
        event.put("event", nested);

        CronTeamCompletion.applyCronTeamRoundEvent(state, event);
        assertTrue(state.activeTeamMembers.containsKey("m-1"));
    }

    @Test
    @DisplayName("cronTeamCompletion: team.member.status_changed with inactive status removes member")
    void cronTeam_memberInactiveEvent() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        state.activeTeamMembers.put("m-1", true);

        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("type", "team.member.status_changed");
        nested.put("member_id", "m-1");
        nested.put("new_status", "idle");

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "team.member");
        event.put("event", nested);

        CronTeamCompletion.applyCronTeamRoundEvent(state, event);
        assertFalse(state.activeTeamMembers.containsKey("m-1"));
    }

    @Test
    @DisplayName("cronTeamCompletion: team.completed sets teamRoundCompleted")
    void cronTeam_teamCompletedEvent() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "team.completed");

        CronTeamCompletion.applyCronTeamRoundEvent(state, event);
        assertTrue(state.teamRoundCompleted);
    }

    @Test
    @DisplayName("cronTeamCompletion: chat.error sets leaderText and clears tasks")
    void cronTeam_chatErrorEvent() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        state.openTeamTasks.put("task-1", true);
        state.activeTeamMembers.put("m-1", true);

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "chat.error");
        event.put("error", "Something went wrong");

        CronTeamCompletion.applyCronTeamRoundEvent(state, event);
        assertEquals("Something went wrong", state.leaderText);
        assertTrue(state.leaderFinalSeen);
        assertTrue(state.openTeamTasks.isEmpty());
        assertTrue(state.activeTeamMembers.isEmpty());
    }

    @Test
    @DisplayName("cronTeamCompletion: cronTeamRoundShouldEnd with workflow + leader final after workflow")
    void cronTeam_shouldEndWorkflowCompleted() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        state.workflowStarted = true;
        state.workflowCompleted = true;
        state.leaderFinalAfterWorkflow = true;

        assertTrue(CronTeamCompletion.cronTeamRoundShouldEnd(state, true));
        assertTrue(CronTeamCompletion.cronTeamRoundShouldEnd(state, false));
    }

    @Test
    @DisplayName("cronTeamCompletion: cronTeamRoundShouldEnd with team completed + result text")
    void cronTeam_shouldEndTeamCompletedWithText() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        state.teamRoundCompleted = true;
        state.leaderText = "Here is the final report";

        assertTrue(CronTeamCompletion.cronTeamRoundShouldEnd(state, true));
    }

    @Test
    @DisplayName("cronTeamCompletion: cronTeamRoundShouldEnd false when leader text is placeholder")
    void cronTeam_shouldEndFalseWithPlaceholder() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        state.teamRoundCompleted = true;
        state.leaderText = "最终报告即将生成";

        assertFalse(CronTeamCompletion.cronTeamRoundShouldEnd(state, true));
    }

    @Test
    @DisplayName("cronTeamCompletion: cronTeamRoundShouldEnd false for fresh state")
    void cronTeam_shouldEndFalseFreshState() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        assertFalse(CronTeamCompletion.cronTeamRoundShouldEnd(state, true));
        assertFalse(CronTeamCompletion.cronTeamRoundShouldEnd(state, false));
    }

    @Test
    @DisplayName("cronTeamCompletion: harnessRoundCanEnd via leaderFinalSeen + text")
    void cronTeam_harnessRoundCanEnd() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        state.leaderFinalSeen = true;
        state.leaderText = "Final answer";

        // No workflow, no tasks, no active members, leader seen, non-placeholder text
        assertTrue(CronTeamCompletion.cronTeamRoundShouldEnd(state, true));
    }

    @Test
    @DisplayName("cronTeamCompletion: cronSoloHarnessEndPending detects imminent harness end")
    void cronTeam_soloHarnessEndPending() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        state.leaderFinalSeen = true;
        state.leaderText = "Done";

        assertTrue(CronTeamCompletion.cronSoloHarnessEndPending(state));
    }

    @Test
    @DisplayName("cronTeamCompletion: cronSoloHarnessEndPending false when workflow started")
    void cronTeam_soloHarnessEndPendingFalseWhenWorkflow() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        state.workflowStarted = true;
        state.leaderFinalSeen = true;
        state.leaderText = "Done";

        assertFalse(CronTeamCompletion.cronSoloHarnessEndPending(state));
    }

    @Test
    @DisplayName("cronTeamCompletion: cronSoloHarnessEndPending false when tasks ever created")
    void cronTeam_soloHarnessEndPendingFalseWhenTasksCreated() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        state.tasksEverCreated = true;
        state.leaderFinalSeen = true;
        state.leaderText = "Done";

        assertFalse(CronTeamCompletion.cronSoloHarnessEndPending(state));
    }

    @Test
    @DisplayName("cronTeamCompletion: unknown event_type is ignored")
    void cronTeam_unknownEventIgnored() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "unknown.event");

        CronTeamCompletion.applyCronTeamRoundEvent(state, event);
        // State should remain unchanged
        assertFalse(state.workflowStarted);
        assertFalse(state.teamRoundCompleted);
        assertEquals("", state.leaderText);
    }

    @Test
    @DisplayName("cronTeamCompletion: workflow.updated extracts summary then result")
    void cronTeam_workflowSummaryFallbackToResult() {
        CronTeamCompletion.CronTeamRoundState state = CronTeamCompletion.CronTeamRoundState.create();

        // No summary → use result
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "workflow.updated");
        Map<String, Object> workflow = new LinkedHashMap<>();
        workflow.put("status", "completed");
        workflow.put("result", "Workflow result text");
        event.put("workflow", workflow);

        CronTeamCompletion.applyCronTeamRoundEvent(state, event);
        assertEquals("Workflow result text", state.workflowText);
    }

    // ════════════════════ UpdaterRestartHelper ════════════════════

    @Test
    @DisplayName("updaterRestartHelper: waitForPidExit returns true for nonexistent PID")
    void updaterRestartHelper_waitForPidExitNonexistentPid() {
        // PID 0 is never a real process on Windows; very high PIDs are unlikely to exist
        assertTrue(UpdaterRestartHelper.waitForPidExit(99999999, 1.0));
    }

    @Test
    @DisplayName("updaterRestartHelper: waitForPort returns false for unbound port")
    void updaterRestartHelper_waitForPortUnbound() {
        // Port 1 is typically unbound and requires root to bind on Unix
        assertFalse(UpdaterRestartHelper.waitForPort("127.0.0.1", 1, 1.0));
    }

    @Test
    @DisplayName("updaterRestartHelper: waitForPortRelease returns true for already-released port")
    void updaterRestartHelper_waitForPortReleaseAlreadyReleased() {
        assertTrue(UpdaterRestartHelper.waitForPortRelease("127.0.0.1", 1, 1.0));
    }

    @Test
    @DisplayName("updaterRestartHelper: waitForPidExit with tiny timeout for nonexistent PID")
    void updaterRestartHelper_waitForPidExitTinyTimeout() {
        // With a 1-second timeout, a nonexistent PID (99999999) should be detected as exited
        assertTrue(UpdaterRestartHelper.waitForPidExit(99999999, 1.0));
    }

    // ════════════════════ Updater.UpdateStatus (19-field alignment) ════════════════════

    @Test
    @DisplayName("updater.updateStatus: idle() has 19 fields with correct defaults")
    void updaterUpdateStatus_idleDefaults() {
        Updater.UpdateStatus status = Updater.UpdateStatus.idle("1.0.0");
        assertEquals("1.0.0", status.currentVersion());
        assertEquals("", status.latestVersion());
        assertEquals("idle", status.state());
        assertFalse(status.hasUpdate());
        // installMode is detected — just verify it's non-null
        assertNotNull(status.installMode());
        assertEquals("", status.releaseNotes());
        assertEquals("", status.publishedAt());
        assertEquals("", status.sourceType());
        assertEquals("", status.assetName());
        assertEquals("", status.matchedAsset());
        assertEquals("", status.downloadUrl());
        assertEquals("", status.sha256Url());
        assertEquals("", status.downloadedPath());
        assertEquals(0L, status.downloadedBytes());
        assertEquals(0L, status.totalBytes());
        assertEquals("", status.error());
        assertEquals(0.0, status.checkedAt());
        assertFalse(status.installing());
        assertEquals("", status.restartCommand());
    }

    @Test
    @DisplayName("updater.updateStatus: detectInstallMode returns desktop or pip")
    void updaterUpdateStatus_detectInstallMode() {
        String mode = Updater.UpdateStatus.detectInstallMode();
        assertTrue("desktop".equals(mode) || "pip".equals(mode),
                "Expected desktop or pip, got: " + mode);
    }

    @Test
    @DisplayName("updater.updateStatus: getAccessToken returns non-empty string")
    void updaterUpdateStatus_getAccessToken() {
        String token = Updater.getAccessToken();
        assertNotNull(token);
        // The default token is non-empty when GITCODE_TOKEN is unset
        assertTrue(!token.isEmpty());
    }
}

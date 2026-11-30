/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.trajectory;

import com.openjiuwen.extensions.trajectory.OtlpSpanRecord;
import com.openjiuwen.extensions.trajectory.OtlpSpanSnapshotRecord;
import com.openjiuwen.extensions.trajectory.StreamFrameRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Router behavior tests: session partitioning, snapshot coalescing and frame
 * routing.
 *
 * @since 0.2.5
 */
class TrajectorySessionSinkRouterTest {

    private static final String SESSION = "router-session";
    private static final String TRACE = "a".repeat(32);
    private static final String SPAN = "1".repeat(16);

    @TempDir
    Path tempDir;

    private TrajectorySessionSinkRouter router;
    private List<TrajectoryCommit> commits;

    @BeforeEach
    void setUp() {
        commits = new CopyOnWriteArrayList<>();
        router = new TrajectorySessionSinkRouter(TrajectorySettings.disabled(), tempDir,
                commits::add);
    }

    @AfterEach
    void tearDown() {
        router.close();
    }

    @Test
    void finalRecordRoutesByConversationIdAndCommits() {
        router.consume(record(SESSION, null));

        await().atMost(java.time.Duration.ofSeconds(2)).until(() -> !commits.isEmpty());
        assertThat(commits.get(0).sessionId()).isEqualTo(SESSION);
        assertThat(commits.get(0).traceId()).isEqualTo(TRACE);
        assertThat(router.hasData(SESSION)).isTrue();
    }

    @Test
    void mismatchedSubjectSessionIsRejected() {
        router.consume(record(SESSION, "other-session"));

        await().pollDelay(java.time.Duration.ofMillis(300))
                .atMost(java.time.Duration.ofMillis(600))
                .until(() -> commits.isEmpty());
        assertThat(router.hasData(SESSION)).isFalse();
    }

    @Test
    void snapshotsCoalescePerSpan() {
        router.consumeSnapshot(snapshot(0L));
        router.consumeSnapshot(snapshot(1L));
        router.consumeSnapshot(snapshot(2L));

        TrajectoryReader reader = new TrajectoryReader(tempDir);
        await().atMost(java.time.Duration.ofSeconds(2)).untilAsserted(() -> {
            Map<String, Object> page = reader.subjectRecords(SESSION, "main", 0L, 10, 4096);
            List<?> records = (List<?>) page.get("records");
            assertThat(records).hasSize(1);
            assertThat(records.get(0))
                    .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                    .containsEntry("record_revision", 2L);
        });
    }

    @Test
    void frameFollowsTraceSessionLearnedFromSpan() {
        router.consume(record(SESSION, null));
        router.consumeStreamFrame(new StreamFrameRecord(TRACE, SPAN, null, 1L,
                StreamFrameRecord.KIND_TEXT_DELTA, 1L, "hello", null, null, null));

        await().atMost(java.time.Duration.ofSeconds(2)).until(() -> commits.size() >= 2);
        TrajectoryReader reader = new TrajectoryReader(tempDir);
        Map<String, Object> frames = reader.streamFrames(SESSION, 0L, 10);
        List<?> items = (List<?>) frames.get("frames");
        assertThat(items).hasSize(1);
    }

    @Test
    void frameOfUnknownTraceIsDropped() {
        router.consumeStreamFrame(new StreamFrameRecord("b".repeat(32), SPAN, null, 1L,
                StreamFrameRecord.KIND_TEXT_DELTA, 1L, "ghost", null, null, null));

        await().pollDelay(java.time.Duration.ofMillis(300))
                .atMost(java.time.Duration.ofMillis(600))
                .until(commits::isEmpty);
        assertThat(router.hasData(SESSION)).isFalse();
    }

    @Test
    void clearSessionRemovesStoredData() {
        router.consume(record(SESSION, null));
        await().atMost(java.time.Duration.ofSeconds(2)).until(() -> router.hasData(SESSION));
        router.clearSession(SESSION);
        assertThat(router.hasData(SESSION)).isFalse();
    }

    private static OtlpSpanRecord record(String sessionId, String subjectSessionId) {
        return new OtlpSpanRecord(TRACE, SPAN, null, sessionId, "req-1", "run-1", "work",
                "main", "Assistant", "main_agent", null, subjectSessionId, "inference",
                0L, "2", false, 42L, "{\"resourceSpans\":[]}");
    }

    private static OtlpSpanSnapshotRecord snapshot(long revision) {
        return new OtlpSpanSnapshotRecord(TRACE, SPAN, null, SESSION, "req-1", "run-1",
                "work", "main", "Assistant", "main_agent", null, SESSION, "inference",
                revision, "2", "started", 41L, "{\"resourceSpans\":[]}");
    }
}

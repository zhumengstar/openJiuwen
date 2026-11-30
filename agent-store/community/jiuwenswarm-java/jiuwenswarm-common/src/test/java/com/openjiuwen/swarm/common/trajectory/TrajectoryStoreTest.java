/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.trajectory;

import com.openjiuwen.extensions.trajectory.OtlpSpanRecord;
import com.openjiuwen.extensions.trajectory.OtlpSpanSnapshotRecord;
import com.openjiuwen.extensions.trajectory.StreamFrameRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for the per-session trajectory store write path.
 *
 * @since 0.2.5
 */
class TrajectoryStoreTest {

    private static final String SESSION = "store-session";

    @TempDir
    Path tempDir;

    @Test
    void openCreatesDatabaseAtHashedLayout() {
        try (TrajectoryStore store = TrajectoryStore.open(SESSION, tempDir)) {
            Path expected = tempDir.resolve("sessions")
                    .resolve(TrajectoryPaths.sha256Hex(SESSION).substring(0, 2))
                    .resolve(TrajectoryPaths.sha256Hex(SESSION) + ".sqlite3");
            assertThat(store.databaseFile()).isEqualTo(expected);
            assertThat(store.databaseFile()).exists();
            assertThat(store.storeEpoch()).isNotBlank();
            assertThat(store.sessionId()).isEqualTo(SESSION);
        }
    }

    @Test
    void upsertFinalReplacesSameSpanWithoutConflict() {
        try (TrajectoryStore store = TrajectoryStore.open(SESSION, tempDir)) {
            OtlpSpanRecord first = finalRecord("t1".repeat(16), "1111111111111111",
                    "{\"v\":1}");
            TrajectoryCommit commit = store.upsertFinal(first);
            assertThat(commit.revision()).isEqualTo(1L);
            assertThat(commit.lifecycle()).isEqualTo("final");
            assertThat(commit.storeEpoch()).isEqualTo(store.storeEpoch());

            OtlpSpanRecord updated = finalRecord("t1".repeat(16), "1111111111111111",
                    "{\"v\":2}");
            TrajectoryCommit second = store.upsertFinal(updated);
            assertThat(second.revision()).isEqualTo(2L);

            assertThat(store.hasData()).isTrue();
        }
    }

    @Test
    void snapshotThenFinalAdvancesWatermarks() {
        try (TrajectoryStore store = TrajectoryStore.open(SESSION, tempDir)) {
            TrajectoryCommit snapshot = store.upsertSnapshot(snapshotRecord(
                    "t2".repeat(16), "2222222222222222"));
            assertThat(snapshot.lifecycle()).isEqualTo("running");
            TrajectoryCommit frame = store.appendFrame(frameRecord(
                    "t2".repeat(16), "2222222222222222", "hello"));
            assertThat(frame.frameSeq()).isEqualTo(1L);
            TrajectoryCommit finalCommit = store.upsertFinal(finalRecord(
                    "t2".repeat(16), "2222222222222222", "{}"));
            assertThat(finalCommit.revision()).isEqualTo(2L);
            assertThat(finalCommit.frameSeq()).isEqualTo(1L);
        }
    }

    @Test
    void nextTurnIncrementsPersistently() {
        try (TrajectoryStore store = TrajectoryStore.open(SESSION, tempDir)) {
            TrajectoryStore.TurnAllocation first = store.nextTurn();
            TrajectoryStore.TurnAllocation second = store.nextTurn();
            assertThat(first.turnNumber()).isEqualTo(1L);
            assertThat(second.turnNumber()).isEqualTo(2L);
            assertThat(first.requestNumber()).isEqualTo(1L);
            assertThat(second.requestNumber()).isEqualTo(2L);
            assertThat(first.turnId()).isNotEqualTo(second.turnId());
        }
    }

    @Test
    void clearRemovesRowsButKeepsStore() {
        try (TrajectoryStore store = TrajectoryStore.open(SESSION, tempDir)) {
            store.upsertFinal(finalRecord("t3".repeat(16), "3333333333333331", "{}"));
            store.appendFrame(frameRecord("t3".repeat(16), "3333333333333331", "x"));
            assertThat(store.hasData()).isTrue();
            store.clear();
            assertThat(store.hasData()).isFalse();
            assertThat(store.databaseFile()).exists();
        }
    }

    @Test
    void projectsUsageAndInferenceIdFromOtlp() {
        try (TrajectoryStore store = TrajectoryStore.open(SESSION, tempDir)) {
            store.upsertFinal(finalRecord("t4".repeat(16), "4444444444444444",
                    otlpWithUsage()));
            TrajectoryReader reader = new TrajectoryReader(tempDir);
            var usage = reader.usage(SESSION);
            List<?> items = (List<?>) usage.get("items");
            assertThat(items).hasSize(1);
        }
    }

    @Test
    void rejectsProjectionWhenDetailBudgetExceeded() {
        try (TrajectoryStore store = TrajectoryStore.open(SESSION, tempDir)) {
            String bigJson = "{\"resourceSpans\":[],\"pad\":\"" + "x".repeat(2048) + "\"}";
            store.upsertFinal(finalRecord("t5".repeat(16), "5555555555555555", bigJson));
            TrajectoryReader reader = new TrajectoryReader(tempDir);
            var response = reader.subjectRecords(SESSION, "main", 0L, 10, 64);
            List<?> records = (List<?>) response.get("records");
            assertThat(records).hasSize(1);
            assertThat(records.get(0)).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                    .containsEntry("otlp", null)
                    .containsEntry("projection_omitted", "record_too_large");
        }
    }

    private static OtlpSpanRecord finalRecord(String traceId, String spanId, String otlpJson) {
        return new OtlpSpanRecord(traceId, spanId, null, SESSION, "req-1", "run-1",
                "work", "main", "Assistant", "main_agent", null, SESSION, "inference",
                0L, "2", false, 42L, otlpJson);
    }

    private static OtlpSpanSnapshotRecord snapshotRecord(String traceId, String spanId) {
        return new OtlpSpanSnapshotRecord(traceId, spanId, null, SESSION, "req-1", "run-1",
                "work", "main", "Assistant", "main_agent", null, SESSION, "inference",
                0L, "2", "started", 41L, "{}");
    }

    private static StreamFrameRecord frameRecord(String traceId, String spanId, String text) {
        return new StreamFrameRecord(traceId, spanId, "main", 1L,
                StreamFrameRecord.KIND_TEXT_DELTA, 43L, text, null, null, null);
    }

    private static String otlpWithUsage() {
        return "{\"resourceSpans\":[{\"scopeSpans\":[{\"spans\":[{"
                + "\"traceId\":\"" + "t4".repeat(16) + "\","
                + "\"spanId\":\"4444444444444444\","
                + "\"startTimeUnixNano\":\"1000\","
                + "\"attributes\":["
                + "{\"key\":\"openjiuwen.inference.id\",\"value\":{\"stringValue\":\"inf-1\"}},"
                + "{\"key\":\"gen_ai.usage.input_tokens\",\"value\":{\"intValue\":\"11\"}},"
                + "{\"key\":\"gen_ai.usage.output_tokens\",\"value\":{\"intValue\":\"5\"}},"
                + "{\"key\":\"gen_ai.usage.total_tokens\",\"value\":{\"intValue\":\"16\"}}"
                + "]}]}]}]}";
    }
}

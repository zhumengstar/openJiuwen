/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.trajectory;

import com.openjiuwen.extensions.trajectory.OtlpSpanRecord;
import com.openjiuwen.extensions.trajectory.StreamFrameRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contract tests for the read-side payloads the WebUI trajectory client
 * validates.
 *
 * @since 0.2.5
 */
class TrajectoryReaderTest {

    private static final String SESSION = "reader-session";
    private static final String TRACE = "c".repeat(32);
    private static final String SPAN = "7".repeat(16);
    private static final String OTLP = "{\"resourceSpans\":[{\"scopeSpans\":[{\"spans\":[{"
            + "\"traceId\":\"" + TRACE + "\",\"spanId\":\"" + SPAN + "\","
            + "\"startTimeUnixNano\":\"1000\",\"endTimeUnixNano\":\"2000\","
            + "\"attributes\":["
            + "{\"key\":\"openjiuwen.inference.id\",\"value\":{\"stringValue\":\"inf-9\"}},"
            + "{\"key\":\"gen_ai.usage.input_tokens\",\"value\":{\"intValue\":\"11\"}},"
            + "{\"key\":\"gen_ai.usage.output_tokens\",\"value\":{\"intValue\":\"5\"}},"
            + "{\"key\":\"gen_ai.usage.total_tokens\",\"value\":{\"intValue\":\"16\"}}"
            + "]}]}]}]}";

    @TempDir
    Path tempDir;

    private TrajectoryReader reader;
    private TrajectoryStore store;

    @BeforeEach
    void setUp() {
        store = TrajectoryStore.open(SESSION, tempDir);
        reader = new TrajectoryReader(tempDir);
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    @Test
    @SuppressWarnings("unchecked")
    void subjectsListsMainSubjectWithCountsAndWatermark() {
        store.upsertFinal(finalRecord());
        Map<String, Object> response = reader.listSubjects(SESSION);

        assertThat(response.get("schema_version")).isEqualTo(1);
        assertThat(response.get("session_id")).isEqualTo(SESSION);
        assertThat(response.get("store_epoch")).isEqualTo(store.storeEpoch());
        List<Map<String, Object>> items = (List<Map<String, Object>>) response.get("items");
        assertThat(items).hasSize(1);
        Map<String, Object> main = items.get(0);
        assertThat(main.get("subject_id")).isEqualTo("main");
        assertThat(main.get("kind")).isEqualTo("main_agent");
        assertThat(((Number) main.get("record_count")).longValue()).isEqualTo(1L);
        assertThat(((Number) main.get("trace_count")).longValue()).isEqualTo(1L);
        assertThat(String.valueOf(main.get("first_start_time_unix_nano"))).isEqualTo("1000");
        assertThat(((Number) main.get("revision")).longValue()).isEqualTo(1L);
        assertThat(main.get("running")).isEqualTo(Boolean.FALSE);
        assertThat(((Number) response.get("watermark")).longValue()).isEqualTo(1L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void emptySessionReturnsEmptySubjects() {
        Map<String, Object> response = reader.listSubjects(SESSION);
        assertThat((List<?>) response.get("items")).isEmpty();
        assertThat(((Number) response.get("watermark")).longValue()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void subjectRecordsReturnInlineOtlpAndPaging() {
        store.upsertFinal(finalRecord());
        Map<String, Object> response = reader.subjectRecords(SESSION, "main", 0L, 10, 4096);

        assertThat(response.get("session_id")).isEqualTo(SESSION);
        assertThat(response.get("subject_id")).isEqualTo("main");
        assertThat(response.get("reset")).isEqualTo(Boolean.TRUE);
        assertThat(response.get("has_more")).isEqualTo(Boolean.FALSE);
        List<Map<String, Object>> records = (List<Map<String, Object>>) response.get("records");
        assertThat(records).hasSize(1);
        Map<String, Object> record = records.get(0);
        assertThat(record.get("record_id")).isEqualTo(TRACE + ":" + SPAN);
        assertThat(record.get("trace_id")).isEqualTo(TRACE);
        assertThat(record.get("span_id")).isEqualTo(SPAN);
        assertThat(record.get("lifecycle")).isEqualTo("final");
        assertThat(record.get("operation")).isEqualTo("upsert");
        assertThat(record.get("raw_valid")).isEqualTo(Boolean.TRUE);
        assertThat(record.get("otlp")).isNotNull();

        Map<String, Object> second = reader.subjectRecords(SESSION, "main", 1L, 10, 4096);
        assertThat((List<?>) second.get("records")).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void usageAggregatesProjectedTokens() {
        store.upsertFinal(finalRecord());
        Map<String, Object> response = reader.usage(SESSION);

        assertThat(response.get("scope")).isEqualTo("session");
        assertThat(response.get("store_epoch")).isEqualTo(store.storeEpoch());
        List<Map<String, Object>> items = (List<Map<String, Object>>) response.get("items");
        assertThat(items).hasSize(1);
        Map<String, Object> item = items.get(0);
        assertThat(item.get("trace_id")).isEqualTo(TRACE);
        assertThat(item.get("inference_id")).isEqualTo("inf-9");
        assertThat(String.valueOf(item.get("start_time_unix_nano"))).isEqualTo("1000");
        Map<String, Object> usage = (Map<String, Object>) item.get("usage");
        assertThat(((Number) usage.get("input")).longValue()).isEqualTo(11L);
        assertThat(((Number) usage.get("output")).longValue()).isEqualTo(5L);
        assertThat(((Number) usage.get("total")).longValue()).isEqualTo(16L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamFramesPageAppendsInOrder() {
        store.appendFrame(frame(1L, "hello "));
        store.appendFrame(frame(2L, "world"));
        Map<String, Object> response = reader.streamFrames(SESSION, 0L, 10);

        List<Map<String, Object>> frames = (List<Map<String, Object>>) response.get("frames");
        assertThat(frames).hasSize(2);
        assertThat(frames.get(0).get("text")).isEqualTo("hello ");
        assertThat(frames.get(1).get("text")).isEqualTo("world");
        assertThat(frames.get(1).get("kind")).isEqualTo("text-delta");
        assertThat(response.get("has_more")).isEqualTo(Boolean.FALSE);
    }

    @Test
    void rawRecordReturnsStoredOtlpJson() {
        store.upsertFinal(finalRecord());
        assertThat(reader.rawRecord(SESSION, TRACE, SPAN)).isEqualTo(OTLP);
        assertThat(reader.rawRecord(SESSION, "d".repeat(32), SPAN)).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void archiveCarriesBase64RecordsAndAddressedEnvelope() {
        store.upsertFinal(finalRecord());
        Map<String, Object> archive = reader.exportArchive(SESSION, "addressed");

        assertThat(archive.get("format")).isEqualTo("openjiuwen.trajectory.archive");
        assertThat(archive.get("archive_version")).isEqualTo(2);
        assertThat(archive.get("session_id")).isEqualTo(SESSION);
        assertThat(archive.get("content_addressed")).isEqualTo(Boolean.TRUE);
        assertThat((Map<?, ?>) archive.get("sequences")).isEmpty();
        assertThat((Map<?, ?>) archive.get("blobs")).isEmpty();
        List<Map<String, Object>> records = (List<Map<String, Object>>) archive.get("records");
        assertThat(records).hasSize(1);
        Map<String, Object> record = records.get(0);
        assertThat(record.get("record_id")).isEqualTo(TRACE + ":" + SPAN);
        assertThat(record.get("lifecycle")).isEqualTo("final");
        String decoded = new String(Base64.getDecoder().decode(
                (String) record.get("raw_json_base64")), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(decoded).isEqualTo(OTLP);
        assertThat(record.get("otlp")).isNotNull();
    }

    private OtlpSpanRecord finalRecord() {
        return new OtlpSpanRecord(TRACE, SPAN, null, SESSION, "req-1", "run-1", "work",
                "main", "Assistant", "main_agent", null, SESSION, "inference", 0L, "2",
                false, 2000L, OTLP);
    }

    private StreamFrameRecord frame(long sequence, String text) {
        return new StreamFrameRecord(TRACE, SPAN, "main", sequence,
                StreamFrameRecord.KIND_TEXT_DELTA, 43L, text, null, null, null);
    }
}

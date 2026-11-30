/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ToolCallIdLedger: numbering continues across runs, known core ids map back to their display ids.
 */
class ToolCallIdLedgerTest {
    @Test
    void numberingContinuesAcrossRunsPerToolName() {
        ToolCallIdLedger ledger = new ToolCallIdLedger();

        assertThat(ledger.beginRun()).isZero();
        assertThat(ledger.nextSeq("bash")).isZero();
        assertThat(ledger.nextSeq("read_file")).isZero();
        ledger.recordStarted("core-1", "t-tc-0-0-bash", Map.of());

        assertThat(ledger.beginRun()).as("resumed run").isEqualTo(1);
        assertThat(ledger.displayIdOf("core-1")).contains("t-tc-0-0-bash");
        assertThat(ledger.displayIdOf("core-2")).isEmpty();
        assertThat(ledger.nextSeq("bash")).isEqualTo(1);
    }

    @Test
    void startedCallIsTakenBackOnceByLaterRun() {
        ToolCallIdLedger ledger = new ToolCallIdLedger();
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("id", "t-tc-0-0-write_file");
        call.put("input", Map.of("path", "a.md"));
        ledger.recordStarted("core-w", "t-tc-0-0-write_file", call);
        call.put("status", "changed after recording");

        assertThat(ledger.takePending("core-w")).hasValueSatisfying(pending -> {
            assertThat(pending.get("id")).isEqualTo("t-tc-0-0-write_file");
            assertThat(pending).doesNotContainKey("status");
        });
        assertThat(ledger.takePending("core-w")).as("taken once").isEmpty();
        assertThat(ledger.takePending("core-x")).isEmpty();
    }
}

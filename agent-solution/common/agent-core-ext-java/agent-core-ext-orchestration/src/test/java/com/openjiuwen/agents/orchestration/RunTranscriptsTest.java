/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * RunTranscripts 的 owner 分区、每 run 独立森林与最近 50 次运行保留语义测试。
 *
 * @since 0.1.3
 */
class RunTranscriptsTest {
    @Test
    void begin_twoOwners_partitionSequencesAndForests() {
        RunTranscripts transcripts = new RunTranscripts();

        RunTranscripts.Run firstA = transcripts.begin("session-a", "wf-a-1", "first");
        RunTranscripts.Run secondA = transcripts.begin("session-a", "wf-a-2", "second");
        RunTranscripts.Run firstB = transcripts.begin("session-b", "wf-b-1", "other");

        assertThat(firstA.prefix()).isEqualTo("r1");
        assertThat(secondA.prefix()).isEqualTo("r2");
        assertThat(firstB.prefix()).isEqualTo("r1");
        assertThat(firstA.forest()).isNotSameAs(secondA.forest());
        assertThat(transcripts.runsOf("session-a")).containsExactly(firstA, secondA);
        assertThat(transcripts.runsOf("session-b")).containsExactly(firstB);
        assertThat(transcripts.find("session-b", "wf-a-1")).isEmpty();
    }

    @Test
    void begin_fiftyFirstRun_evictsOldestAndKeepsNewest() {
        RunTranscripts transcripts = new RunTranscripts();
        for (int index = 0; index <= RunTranscripts.MAX_RUNS_PER_OWNER; index++) {
            transcripts.begin("session-a", "wf-" + index, "question-" + index);
        }

        List<RunTranscripts.Run> retained = transcripts.runsOf("session-a");

        assertThat(retained).hasSize(RunTranscripts.MAX_RUNS_PER_OWNER);
        assertThat(retained.get(0).prefix()).isEqualTo("r2");
        assertThat(retained.get(retained.size() - 1).prefix()).isEqualTo("r51");
        assertThat(transcripts.find("session-a", "wf-0")).isEmpty();
        assertThat(transcripts.find("session-a", "wf-50")).isPresent();
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEvalRecords.BenchmarkRun;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEvalRecords.EvalCase;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEvalRecords.EvalSet;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEvalRecords.GradingExpectation;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEvalRecords.GradingResult;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEvalRecords.MetricStats;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEvalRecords.RunTiming;

/**
 * Tests for the migrated eval-side data records in
 * {@link SkillDevEvalRecords}.
 */
class SkillDevEvalRecordsTest {

    @Nested
    @DisplayName("EvalCase")
    class EvalCaseTests {

        @Test
        void twoArgConstructorDefaultsToEmptyLists() {
            EvalCase c = new EvalCase(1, "hello");
            assertThat(c.expectedOutput()).isEmpty();
            assertThat(c.files()).isEmpty();
            assertThat(c.expectations()).isEmpty();
        }

        @Test
        void toDictIncludesAllFields() {
            EvalCase c = new EvalCase(2, "p", "out",
                    List.of("a.py"), List.of("a passes"));
            Map<String, Object> d = c.toDict();
            assertThat(d).containsEntry("id", 2);
            assertThat(d).containsEntry("prompt", "p");
            assertThat(d).containsEntry("expected_output", "out");
            assertThat(d.get("files").toString()).contains("a.py");
            assertThat(d.get("expectations").toString()).contains("a passes");
        }
    }

    @Nested
    @DisplayName("EvalSet")
    class EvalSetTests {

        @Test
        void fromDictRoundTrip() {
            EvalCase c = new EvalCase(1, "p", "out",
                    List.of("a.py"), List.of("e1"));
            EvalSet original = new EvalSet("reviewer", List.of(c));
            EvalSet decoded = EvalSet.fromDict(original.toDict());
            assertThat(decoded.skillName()).isEqualTo("reviewer");
            assertThat(decoded.evals()).hasSize(1);
            assertThat(decoded.evals().get(0).id()).isEqualTo(1);
            assertThat(decoded.evals().get(0).prompt()).isEqualTo("p");
        }

        @Test
        void fromDictNullInputReturnsEmpty() {
            EvalSet e = EvalSet.fromDict(null);
            assertThat(e.skillName()).isEmpty();
            assertThat(e.evals()).isEmpty();
        }
    }

    @Nested
    @DisplayName("GradingExpectation")
    class GradingExpectationTests {

        @Test
        void toDictCarriesTextPassedAndEvidence() {
            Map<String, Object> d = new GradingExpectation("a", true, "evidence x").toDict();
            assertThat(d).containsEntry("text", "a");
            assertThat(d).containsEntry("passed", true);
            assertThat(d).containsEntry("evidence", "evidence x");
        }

        @Test
        void toDictCoercesNullEvidenceToEmpty() {
            Map<String, Object> d = new GradingExpectation("a", false, null).toDict();
            assertThat(d).containsEntry("evidence", "");
        }
    }

    @Nested
    @DisplayName("GradingResult")
    class GradingResultTests {

        @Test
        void twoArgConstructorComputesPassRate() {
            GradingResult r = new GradingResult(3, 1);
            assertThat(r.passRate()).isCloseTo(0.75, within(0.001));
            assertThat(r.passedCount()).isEqualTo(3);
            assertThat(r.failedCount()).isEqualTo(1);
        }

        @Test
        void toDictSummaryTotalsAndRates() {
            Map<String, Object> d = new GradingResult(2, 2).toDict();
            @SuppressWarnings("unchecked")
            Map<String, Object> summary = (Map<String, Object>) d.get("summary");
            assertThat(summary).containsEntry("passed", 2);
            assertThat(summary).containsEntry("failed", 2);
            assertThat(summary).containsEntry("total", 4);
            assertThat((double) summary.get("pass_rate")).isCloseTo(0.5, within(0.001));
        }
    }

    @Nested
    @DisplayName("RunTiming")
    class RunTimingTests {

        @Test
        void noArgConstructorZeroesAllFields() {
            RunTiming t = new RunTiming();
            assertThat(t.totalTokens()).isZero();
            assertThat(t.durationMs()).isZero();
            assertThat(t.totalDurationSeconds()).isZero();
        }

        @Test
        void toDictCarriesAllFields() {
            RunTiming t = new RunTiming(100, 50, 2.5);
            Map<String, Object> d = t.toDict();
            assertThat(d).containsEntry("total_tokens", 100);
            assertThat(d).containsEntry("duration_ms", 50);
            assertThat((double) d.get("total_duration_seconds")).isCloseTo(2.5, within(0.001));
        }
    }

    @Nested
    @DisplayName("MetricStats")
    class MetricStatsTests {

        @Test
        void noArgConstructorZeroesAllFields() {
            MetricStats m = new MetricStats();
            assertThat(m.mean()).isZero();
        }

        @Test
        void toDictCarriesAllFields() {
            MetricStats m = new MetricStats(1.0, 0.5, 0.0, 2.0);
            Map<String, Object> d = m.toDict();
            assertThat(d).containsEntry("mean", 1.0);
            assertThat(d).containsEntry("min", 0.0);
            assertThat(d).containsEntry("max", 2.0);
        }
    }

    @Nested
    @DisplayName("BenchmarkRun")
    class BenchmarkRunTests {

        @Test
        void threeArgConstructorDefaultsRemainingFields() {
            BenchmarkRun r = new BenchmarkRun(1, "reviewer", "with_skill");
            assertThat(r.runNumber()).isEqualTo(1);
            assertThat(r.passRate()).isZero();
            assertThat(r.timeSeconds()).isZero();
            assertThat(r.tokens()).isZero();
            assertThat(r.expectations()).isEmpty();
        }

        @Test
        void toDictCarriesAllFields() {
            BenchmarkRun r = new BenchmarkRun(
                    1, "reviewer", "baseline", 2, 0.8, 12.5, 1500,
                    List.of(Map.of("k", "v")));
            Map<String, Object> d = r.toDict();
            assertThat(d).containsEntry("eval_id", 1);
            assertThat(d).containsEntry("run_number", 2);
            assertThat((List<?>) d.get("expectations")).hasSize(1);
        }
    }

    private static org.assertj.core.data.Offset<Double> within(double v) {
        return org.assertj.core.data.Offset.offset(v);
    }
}

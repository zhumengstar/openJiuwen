/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import java.util.List;
import java.util.Map;

/**
 * SkillDev eval-side data records.
 *
 * <p>Mirrors the small data records at the bottom of Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/schema.py}
 * (669 lines). The to_dict() / from_dict() helpers are folded into
 * convenience record methods. The {@code SuspensionConfig} class
 * (which has Callable fields) is left for follow-up commits because
 * Java's record syntax does not support the Python {@code Callable}
 * shape cleanly.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>{@link EvalCase}, {@link EvalSet}, {@link GradingExpectation},
 *       {@link GradingResult}, {@link RunTiming},
 *       {@link MetricStats}, {@link BenchmarkRun}: migrated.</li>
 *   <li>{@code SuspensionConfig} and the suspension pull-helpers:
 *       {@code blocked-by-implementation} (Callable fields).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class SkillDevEvalRecords {

    private SkillDevEvalRecords() {
    }

    /**
     * Single test case. Mirrors Python's {@code @dataclass EvalCase}.
     */
    public record EvalCase(int id, String prompt, String expectedOutput,
                              List<String> files, List<String> expectations) {

        public EvalCase(int id, String prompt) {
            this(id, prompt, "", List.of(), List.of());
        }

        public EvalCase {
            files = files == null ? List.of() : List.copyOf(files);
            expectations = expectations == null
                    ? List.of() : List.copyOf(expectations);
        }

        /** Wire-shape dictionary. Mirrors Python's {@code to_dict}. */
        public Map<String, Object> toDict() {
            return Map.of(
                    "id", id,
                    "prompt", prompt,
                    "expected_output", expectedOutput,
                    "files", files,
                    "expectations", expectations);
        }
    }

    /** Full test set. Mirrors Python's {@code @dataclass EvalSet}. */
    public record EvalSet(String skillName, List<EvalCase> evals) {

        public EvalSet {
            evals = evals == null ? List.of() : List.copyOf(evals);
        }

        public EvalSet(String skillName) {
            this(skillName, List.of());
        }

        public Map<String, Object> toDict() {
            return Map.of(
                    "skill_name", skillName,
                    "evals", evals.stream().map(EvalCase::toDict).toList());
        }

        public static EvalSet fromDict(Map<String, Object> data) {
            if (data == null) {
                return new EvalSet("");
            }
            String name = String.valueOf(data.getOrDefault("skill_name", ""));
            Object raw = data.get("evals");
            List<EvalCase> list = new java.util.ArrayList<>();
            if (raw instanceof List<?> l) {
                for (Object o : l) {
                    if (o instanceof Map<?, ?> m) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> em = (Map<String, Object>) m;
                        list.add(new EvalCase(
                                ((Number) em.getOrDefault("id", 0)).intValue(),
                                String.valueOf(em.getOrDefault("prompt", "")),
                                String.valueOf(em.getOrDefault("expected_output", "")),
                                toStringList(em.get("files")),
                                toStringList(em.get("expectations"))));
                    }
                }
            }
            return new EvalSet(name, list);
        }

        private static List<String> toStringList(Object o) {
            if (!(o instanceof List<?> l)) {
                return List.of();
            }
            List<String> out = new java.util.ArrayList<>();
            for (Object e : l) {
                if (e != null) {
                    out.add(String.valueOf(e));
                }
            }
            return out;
        }
    }

    /** Single-assertion grading result. Mirrors Python's
     * {@code @dataclass GradingExpectation}. */
    public record GradingExpectation(String text, boolean passed, String evidence) {
        public Map<String, Object> toDict() {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("text", text);
            m.put("passed", passed);
            m.put("evidence", evidence == null ? "" : evidence);
            return m;
        }
    }

    /** Single-run grading result. Mirrors Python's
     * {@code @dataclass GradingResult}. */
    public record GradingResult(java.util.List<GradingExpectation> expectations,
                                  double passRate, int passedCount, int failedCount) {

        public GradingResult {
            expectations = expectations == null
                    ? List.of() : List.copyOf(expectations);
        }

        public GradingResult(int passedCount, int failedCount) {
            this(List.of(),
                    total(passedCount, failedCount),
                    passedCount,
                    failedCount);
        }

        private static double total(int p, int f) {
            int sum = p + f;
            return sum == 0 ? 0.0 : (double) p / sum;
        }

        public Map<String, Object> toDict() {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("expectations", expectations.stream()
                    .map(GradingExpectation::toDict)
                    .toList());
            m.put("summary", Map.of(
                    "passed", passedCount,
                    "failed", failedCount,
                    "total", passedCount + failedCount,
                    "pass_rate", passRate));
            return m;
        }
    }

    /** Per-run timing data. Mirrors Python's {@code @dataclass RunTiming}. */
    public record RunTiming(int totalTokens, int durationMs,
                              double totalDurationSeconds) {

        public RunTiming() {
            this(0, 0, 0.0);
        }

        public Map<String, Object> toDict() {
            return Map.of(
                    "total_tokens", totalTokens,
                    "duration_ms", durationMs,
                    "total_duration_seconds", totalDurationSeconds);
        }
    }

    /** One metric's statistical summary. Mirrors Python's
     * {@code @dataclass MetricStats}. */
    public record MetricStats(double mean, double stddev,
                                 double min, double max) {

        public MetricStats() {
            this(0.0, 0.0, 0.0, 0.0);
        }

        public Map<String, Object> toDict() {
            return Map.of(
                    "mean", mean,
                    "stddev", stddev,
                    "min", min,
                    "max", max);
        }
    }

    /** One benchmark run. Mirrors Python's
     * {@code @dataclass BenchmarkRun}. */
    public record BenchmarkRun(int evalId, String evalName, String configuration,
                                 int runNumber, double passRate,
                                 double timeSeconds, int tokens,
                                 java.util.List<Map<String, Object>> expectations) {

        public BenchmarkRun(int evalId, String evalName, String configuration) {
            this(evalId, evalName, configuration, 1, 0.0, 0.0, 0,
                    List.of());
        }

        public BenchmarkRun {
            expectations = expectations == null
                    ? List.of() : List.copyOf(expectations);
        }

        public Map<String, Object> toDict() {
            return Map.of(
                    "eval_id", evalId,
                    "eval_name", evalName,
                    "configuration", configuration,
                    "run_number", runNumber,
                    "result", Map.of(
                            "pass_rate", passRate,
                            "time_seconds", timeSeconds,
                            "tokens", tokens),
                    "expectations", expectations);
        }
    }
}

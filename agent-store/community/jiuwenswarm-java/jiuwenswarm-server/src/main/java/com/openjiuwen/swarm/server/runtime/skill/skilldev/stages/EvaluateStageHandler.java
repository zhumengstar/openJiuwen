/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.JsonWriter;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.MiniJsonReader;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevContext;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevEventType;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevStage;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.StageHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * EVALUATE 阶段：Grader 评分 → Benchmark 聚合 → Analyst 分析.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/evaluate_stage.py}.
 * The body has three sub-steps:
 *   1. grade every eval run (per expectation) — mirrors _grade_all_evals.
 *   2. aggregate the grading + timing into a Benchmark — mirrors
 *      _aggregate_benchmark.
 *   3. analyst pass — mirrors _analyze_patterns (deferred).
 * Persists benchmark.json + benchmark.md; emits EVAL_READY with
 * the benchmark dict; advances to REVIEW (suspension point).</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Grader per expectation: writes placeholder GradingResult
 *       (passed=false) — matches Python's "待 Agent 实现" path.</li>
 *   <li>Benchmark aggregation: real math (mean/stddev/min/max) +
 *       delta computation. Self-contained {@code Benchmark} record
 *       (lives in this class) — the existing
 *       {@code SkillDevEvalRecords} set does not include it.</li>
 *   <li>Analyst: deferred; appends a placeholder note to runSummary.</li>
 *   <li>benchmark.json + benchmark.md persistence: done via JsonWriter.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class EvaluateStageHandler extends StageHandler {

    private static final Logger LOG = LoggerFactory.getLogger(EvaluateStageHandler.class);

    @Override
    public CompletableFuture<StageResult> execute(SkillDevContext ctx) {
        int iteration = ctx.getState().iteration();
        Path iterDir = ctx.getWorkspace().resolve("evals").resolve("iteration-" + iteration);

        return ctx.emit(SkillDevEventType.PROGRESS, Map.of("message", "正在对测试结果进行评分..."))
                .thenCompose(v -> gradeAllEvals(ctx, iterDir))
                .thenCompose(v -> ctx.emit(SkillDevEventType.PROGRESS,
                                Map.of("message", "正在聚合 benchmark 统计..."))
                        .thenApply(x -> aggregateBenchmark(ctx, iterDir)))
                .thenCompose(benchmark -> ctx.emit(SkillDevEventType.PROGRESS,
                                Map.of("message", "正在分析评测模式..."))
                        .thenApply(x -> analyzePatterns(benchmark)))
                .thenCompose(benchmark -> {
                    Map<String, Object> benchmarkDict = benchmarkToDict(benchmark);
                    String report = renderBenchmarkMarkdown(benchmark);
                    ctx.getState().setEvalResults(Map.of(
                            "benchmark", benchmarkDict,
                            "report", report));
                    try {
                        Files.createDirectories(iterDir);
                        Files.writeString(iterDir.resolve("benchmark.json"),
                                JsonWriter.toJsonPretty(benchmarkDict), StandardCharsets.UTF_8);
                        Files.writeString(iterDir.resolve("benchmark.md"), report,
                                StandardCharsets.UTF_8);
                    } catch (IOException ex) {
                        LOG.warn("[EvaluateStage] 写 benchmark 文件失败: {}", ex.getMessage());
                    }
                    Map<String, Object> evalReadyPayload = new LinkedHashMap<>();
                    evalReadyPayload.put("benchmark", benchmarkDict);
                    evalReadyPayload.put("iteration", iteration);
                    return ctx.emit(SkillDevEventType.EVAL_READY, evalReadyPayload);
                })
                .thenApply(v -> new StageResult(SkillDevStage.REVIEW))
                .toCompletableFuture();
    }

    /**
     * Step 1: for every eval case × config (with_skill / baseline),
     * write a placeholder GradingResult with one expectation per
     * assertion (passed=false). Mirrors Python's
     * {@code _grade_all_evals} — grader agent deferred.
     */
    private CompletionStage<Void> gradeAllEvals(SkillDevContext ctx, Path iterDir) {
        // 待实现: 实际接入 grader agent（per-expectation LLM call）
        LOG.warn("[EvaluateStage] grader agent 尚未接入，所有 expect 记为 not-passed");
        Map<String, Object> evals = ctx.getState().evals();
        if (evals == null) {
            return CompletableFuture.completedFuture(null);
        }
        Object evalsList = evals.get("evals");
        if (!(evalsList instanceof List<?> cases) || iterDir == null) {
            return CompletableFuture.completedFuture(null);
        }
        for (Object caseObj : cases) {
            if (!(caseObj instanceof Map<?, ?> evalCase)) {
                continue;
            }
            String name = String.valueOf(evalCase.get("name") != null
                    ? evalCase.get("name")
                    : "eval-" + (evalCase.get("id") == null
                            ? "0" : String.valueOf(evalCase.get("id"))));
            Path caseDir = iterDir.resolve(name);
            for (String config : new String[]{"with_skill", "baseline"}) {
                Path configDir = caseDir.resolve(config);
                if (!Files.isDirectory(configDir)) {
                    continue;
                }
                Object expectationsObj = evalCase.get("expectations");
                List<Map<String, Object>> expectationDicts = new ArrayList<>();
                int total = 0;
                if (expectationsObj instanceof List<?> expList) {
                    for (Object exp : expList) {
                        total++;
                        Map<String, Object> gd = new LinkedHashMap<>();
                        gd.put("text", String.valueOf(exp));
                        gd.put("passed", false);
                        gd.put("evidence", "待 Agent 实现");
                        expectationDicts.add(gd);
                    }
                }
                if (total == 0) {
                    Map<String, Object> gd = new LinkedHashMap<>();
                    gd.put("text", "(no expectations declared)");
                    gd.put("passed", false);
                    gd.put("evidence", "待 Agent 实现");
                    expectationDicts.add(gd);
                    total = 1;
                }
                Map<String, Object> grading = new LinkedHashMap<>();
                grading.put("expectations", expectationDicts);
                grading.put("summary", Map.of(
                        "passed", 0,
                        "failed", total,
                        "total", total,
                        "pass_rate", 0.0));
                try {
                    Files.writeString(configDir.resolve("grading.json"),
                            JsonWriter.toJsonPretty(grading), StandardCharsets.UTF_8);
                } catch (IOException ex) {
                    LOG.warn("[EvaluateStage] 写 grading.json 失败: path={} error={}",
                            configDir, ex.getMessage());
                }
            }
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Step 2: walk every grading.json + timing.json under iterDir,
     * aggregate per-config (mean / stddev / min / max for
     * pass_rate / time / tokens), and compute the delta between
     * the first two configs. Mirrors Python's
     * {@code _aggregate_benchmark}.
     */
    private Benchmark aggregateBenchmark(SkillDevContext ctx, Path iterDir) {
        String skillName = "";
        Map<String, Object> plan = ctx.getState().plan();
        if (plan != null) {
            Object name = plan.get("skill_name");
            if (name != null) {
                skillName = String.valueOf(name);
            }
        }
        Map<String, List<BenchmarkRun>> configs = new LinkedHashMap<>();
        Map<String, Object> evals = ctx.getState().evals();
        if (evals != null && evals.get("evals") instanceof List<?> cases && iterDir != null
                && Files.isDirectory(iterDir)) {
            for (Object caseObj : cases) {
                if (!(caseObj instanceof Map<?, ?> evalCase)) {
                    continue;
                }
                String caseName = String.valueOf(evalCase.get("name") != null
                        ? evalCase.get("name")
                        : "eval-" + (evalCase.get("id") == null
                                ? "0" : String.valueOf(evalCase.get("id"))));
                Path caseDir = iterDir.resolve(caseName);
                if (!Files.isDirectory(caseDir)) {
                    continue;
                }
                try {
                    List<Path> configDirs = new ArrayList<>();
                    try (var stream = Files.list(caseDir)) {
                        stream.filter(Files::isDirectory).forEach(configDirs::add);
                    }
                    configDirs.sort((a, b) -> a.getFileName().toString()
                            .compareTo(b.getFileName().toString()));
                    for (Path configDir : configDirs) {
                        String config = configDir.getFileName().toString();
                        Path gradingFile = configDir.resolve("grading.json");
                        Path timingFile = configDir.resolve("timing.json");
                        if (!Files.exists(gradingFile)) {
                            continue;
                        }
                        Map<String, Object> grading = readJson(gradingFile);
                        Map<String, Object> timing = Files.exists(timingFile)
                                ? readJson(timingFile) : Map.of();
                        double passRate = readDouble(grading, "pass_rate", 0.0);
                        double totalSeconds = readDouble(timing, "total_duration_seconds", 0.0);
                        int tokens = (int) readDouble(timing, "total_tokens", 0.0);
                        configs.computeIfAbsent(config, k -> new ArrayList<>())
                                .add(new BenchmarkRun(
                                        evalCase.get("id") instanceof Number n
                                                ? n.intValue() : 0,
                                        caseName, config, passRate, totalSeconds, tokens,
                                        readExpectations(grading)));
                    }
                } catch (IOException ex) {
                    LOG.warn("[EvaluateStage] 遍历 case 目录失败: {}", ex.getMessage());
                }
            }
        }
        Map<String, Object> runSummary = new LinkedHashMap<>();
        for (Map.Entry<String, List<BenchmarkRun>> entry : configs.entrySet()) {
            List<BenchmarkRun> runs = entry.getValue();
            MetricStats passStats = calcStats(runs.stream()
                    .mapToDouble(r -> r.passRate()).toArray());
            MetricStats timeStats = calcStats(runs.stream()
                    .mapToDouble(r -> r.timeSeconds()).toArray());
            MetricStats tokenStats = calcStats(runs.stream()
                    .mapToDouble(r -> r.tokens()).toArray());
            Map<String, Object> stats = new LinkedHashMap<>();
            stats.put("pass_rate", statsToDict(passStats));
            stats.put("time_seconds", statsToDict(timeStats));
            stats.put("tokens", statsToDict(tokenStats));
            runSummary.put(entry.getKey(), stats);
        }
        List<String> configNames = new ArrayList<>(configs.keySet());
        if (configNames.size() >= 2) {
            @SuppressWarnings("unchecked")
            Map<String, Object> a = (Map<String, Object>) runSummary.get(configNames.get(0));
            @SuppressWarnings("unchecked")
            Map<String, Object> b = (Map<String, Object>) runSummary.get(configNames.get(1));
            if (a != null && b != null) {
                Map<String, Object> delta = new LinkedHashMap<>();
                delta.put("pass_rate", String.format("%+.2f",
                        diffMean(a, b, "pass_rate")));
                delta.put("time_seconds", String.format("%+.1f",
                        diffMean(a, b, "time_seconds")));
                delta.put("tokens", String.format("%+.0f",
                        diffMean(a, b, "tokens")));
                runSummary.put("delta", delta);
            }
        }
        List<BenchmarkRun> allRuns = new ArrayList<>();
        for (List<BenchmarkRun> runs : configs.values()) {
            allRuns.addAll(runs);
        }
        return new Benchmark(skillName, allRuns, runSummary, java.time.Instant.now().toString());
    }

    private double diffMean(Map<String, Object> a, Map<String, Object> b, String key) {
        double am = readMean(a, key);
        double bm = readMean(b, key);
        return am - bm;
    }

    private double readMean(Map<String, Object> stats, String key) {
        Object block = stats.get(key);
        if (block instanceof Map<?, ?> m) {
            Object mean = ((Map<?, ?>) m).get("mean");
            if (mean instanceof Number n) {
                return n.doubleValue();
            }
        }
        return 0.0;
    }

    /** Compute mean / stddev / min / max. Mirrors Python's
     * {@code _calc_stats}. */
    static MetricStats calcStats(double[] values) {
        if (values.length == 0) {
            return new MetricStats();
        }
        double sum = 0.0;
        for (double v : values) {
            sum += v;
        }
        double mean = sum / values.length;
        double sqSum = 0.0;
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (double v : values) {
            sqSum += (v - mean) * (v - mean);
            if (v < min) min = v;
            if (v > max) max = v;
        }
        double stddev = values.length > 1
                ? Math.sqrt(sqSum / (values.length - 1))
                : 0.0;
        return new MetricStats(round4(mean), round4(stddev), round4(min), round4(max));
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private Map<String, Object> readJson(Path path) {
        try {
            return MiniJsonReader.readObject(Files.readString(path));
        } catch (IOException ex) {
            LOG.warn("[EvaluateStage] 读 JSON 失败: path={} error={}", path, ex.getMessage());
            return Map.of();
        }
    }

    private double readDouble(Map<String, Object> map, String key, double def) {
        Object v = map.get(key);
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        if (v instanceof Map<?, ?> summary) {
            Object pass = ((Map<?, ?>) summary).get("pass_rate");
            if (pass instanceof Number pn) {
                return pn.doubleValue();
            }
        }
        return def;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> readExpectations(Map<String, Object> grading) {
        Object list = grading.get("expectations");
        if (list instanceof List<?> l) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object item : l) {
                if (item instanceof Map<?, ?>) {
                    out.add((Map<String, Object>) item);
                }
            }
            return out;
        }
        return List.of();
    }

    /** Step 3: analyst pass. Mirrors Python's
     * {@code _analyze_patterns}. The LLM call is deferred
     * (matches Python's "待实现" path); appends a placeholder
     * note to runSummary so the front-end sees the analyst ran. */
    private Benchmark analyzePatterns(Benchmark benchmark) {
        LOG.warn("[EvaluateStage] analyst agent 尚未接入，使用占位 notes");
        @SuppressWarnings("unchecked")
        Map<String, Object> rs = (Map<String, Object>) (Map<String, ?>) benchmark.runSummary();
        rs.put("notes", List.of("评测分析 Agent 尚未接入"));
        return benchmark;
    }

    /** Render the benchmark as a Markdown report. Mirrors Python's
     * {@code _render_benchmark_md}. */
    private String renderBenchmarkMarkdown(Benchmark benchmark) {
        StringBuilder out = new StringBuilder();
        out.append("# Skill Benchmark: ").append(benchmark.skillName()).append("\n\n");
        out.append("**Date**: ").append(benchmark.timestamp()).append("\n\n");
        out.append("## Summary\n\n");
        @SuppressWarnings("unchecked")
        Map<String, Object> rs = (Map<String, Object>) (Map<String, ?>) benchmark.runSummary();
        List<String> configs = new ArrayList<>();
        for (String key : rs.keySet()) {
            if (!"delta".equals(key)) {
                configs.add(key);
            }
        }
        if (configs.size() >= 2) {
            String aName = configs.get(0);
            String bName = configs.get(1);
            @SuppressWarnings("unchecked")
            Map<String, Object> a = (Map<String, Object>) rs.get(aName);
            @SuppressWarnings("unchecked")
            Map<String, Object> b = (Map<String, Object>) rs.get(bName);
            @SuppressWarnings("unchecked")
            Map<String, Object> delta = (Map<String, Object>) rs.getOrDefault("delta",
                    Map.of());
            out.append("| Metric | ").append(aName).append(" | ").append(bName)
                    .append(" | Delta |\n");
            out.append("|--------|---------|---------|-------|\n");
            out.append(formatRow("Pass Rate", a, b, delta, "pass_rate", "%"));
            out.append(formatRow("Time (s)", a, b, delta, "time_seconds", ""));
            out.append(formatRow("Tokens", a, b, delta, "tokens", ""));
        }
        Object notesObj = rs.get("notes");
        if (notesObj instanceof List<?> notes && !notes.isEmpty()) {
            out.append("\n## Analyst Notes\n\n");
            for (Object n : notes) {
                out.append("- ").append(n).append("\n");
            }
        }
        return out.toString();
    }

    private String formatRow(String label, Map<String, Object> a, Map<String, Object> b,
                             Map<String, Object> delta, String key, String suffix) {
        return "| " + label + " | " + formatStat(a, key) + suffix + " | "
                + formatStat(b, key) + suffix + " | "
                + delta.getOrDefault(key, "—") + " |\n";
    }

    private String formatStat(Map<String, Object> stats, String key) {
        Object block = stats.get(key);
        if (block instanceof Map<?, ?>) {
            double mean = readMean(stats, key);
            double stddev = 0.0;
            Object sd = ((Map<?, ?>) block).get("stddev");
            if (sd instanceof Number n) {
                stddev = n.doubleValue();
            }
            if ("pass_rate".equals(key)) {
                return String.format("%.0f%% ± %.0f%%", mean * 100, stddev * 100);
            }
            return String.format("%.2f ± %.2f", mean, stddev);
        }
        return "—";
    }

    private static Map<String, Object> statsToDict(MetricStats s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mean", s.mean());
        m.put("stddev", s.stddev());
        m.put("min", s.min());
        m.put("max", s.max());
        return m;
    }

    private static Map<String, Object> benchmarkToDict(Benchmark b) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("skill_name", b.skillName());
        m.put("runs", b.runs().stream().map(r -> {
            Map<String, Object> rm = new LinkedHashMap<>();
            rm.put("eval_id", r.evalId());
            rm.put("eval_name", r.evalName());
            rm.put("configuration", r.configuration());
            rm.put("pass_rate", r.passRate());
            rm.put("time_seconds", r.timeSeconds());
            rm.put("tokens", r.tokens());
            rm.put("expectations", r.expectations());
            return rm;
        }).toList());
        m.put("run_summary", b.runSummary());
        m.put("timestamp", b.timestamp());
        return m;
    }

    // -- self-contained records (SkillDevEvalRecords doesn't include
    //    Benchmark / MetricStats at this point) ----------------------

    public record MetricStats(double mean, double stddev, double min, double max) {
        public MetricStats() {
            this(0.0, 0.0, 0.0, 0.0);
        }
    }

    public record BenchmarkRun(int evalId, String evalName, String configuration,
                               double passRate, double timeSeconds, int tokens,
                               List<Map<String, Object>> expectations) {
    }

    public record Benchmark(String skillName, List<BenchmarkRun> runs,
                             Map<String, Object> runSummary, String timestamp) {
    }
}

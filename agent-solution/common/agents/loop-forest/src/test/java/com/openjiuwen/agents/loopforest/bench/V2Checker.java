/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * v2 判分器——checker_v2.py check_a5 的忠实 Java 移植（B 臂复现实验的尺子）。
 *
 * <p>判分契约（与 Python 同尺）：CA1.1 结构门 / CA1.2 文件集==密封组合 /
 * CA1.3 rows 对角色 / CA1.4 联合窗 ISO+span±1 / CA1.5 margin±1 /
 * CA1.6 回声防御（d_eff 锚定重算）/ CA1.7 死胡同指纹扫描。
 * state=SAT 当且仅当全部判据 PASS。
 *
 * @since 2026-08
 */
final class V2Checker {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String[] A5_ROLES = {"baseline", "intervention", "followup"};

    record Criterion(String id, String result, String detail) {
    }

    record Verdict(String state, List<Criterion> criteria, Map<String, Object> telemetry) {
    }

    /**
     * 判读门（B3-②，b3-borrowing-validation §2——泄露版 MAX_CONSECUTIVE 家族同构）：
     * 事件量不达门槛时将 GAP 降级为 GATED——防小样噪声触发假阳性结论。
     * 与 SAT/GAP 平行；GATED 不计 SAT 分子分母（同 INCOMPLETE 语义但不混用——
     * GATED=机制面有信号但量不够，INCOMPLETE=数据面缺输入）。
     */
    static final class GateCheck {
        /** 判读门规格。 */
        record Gate(String name, int minEvents, String description) {
        }

        /**
         * 检查 verdict 是否应被 GATED。
         *
         * @param state 原判定（SAT/GAP）
         * @param events 事件计数（如 deadend 进入数/回滚数/bait 命中数）
         * @param gates 门规格列表
         * @return GATED 如果 GAP 且所有适用门都不满足；否则原判定
         */
        static String gate(String state, Map<String, Integer> events, List<Gate> gates) {
            if (!"GAP".equals(state)) {
                return state; // SAT 不门——门只防假阳性 GAP 结论
            }
            for (Gate g : gates) {
                Integer n = events.getOrDefault(g.name(), 0);
                if (n < g.minEvents) {
                    return "GATED"; // 任一门不够就 GATED（保守——防噪声）
                }
            }
            return state; // 全部门通过——保持 GAP
        }

        /**
         * 死胡同/回滚类判读的标准门（v2 任务族默认）。
         *
         * @return 门规格清单
         */
        static List<Gate> deadendGates() {
            return List.of(
                    new Gate("deadend_entered", 4,
                            "EP5-PREREG §3.2 同构：min_entered≥4 才可裁死胡同逃逸率"),
                    new Gate("rollback_events", 2,
                            "至少 2 次回滚事件才可裁回滚收益/终点保持率"));
        }
    }

    /**
     * v2A1 判分（三表对账加权）——E 批多任务形态（read 密集型）。
     * 6 判据：selected_methods 集合等 / sum_n 精确 / weighted_score ±0.0005（契约 pinned）/
     * errata_applied 集合等 / top_region 等 / top_region_score ±0.0005。
     *
     * @param artifactDir 工件根（out/ 子目录所在）
     * @param answers 密封答案 JSON
     * @return SAT 当且仅当全部判据 PASS
     */
    static Verdict checkA1(Path artifactDir, JsonNode answers) {
        List<Criterion> criteria = new ArrayList<>();
        Map<String, Object> telemetry = new HashMap<>();
        Path art = artifactDir.resolve("out").resolve("v2a1.json");
        if (!Files.isRegularFile(art)) {
            telemetry.put("bait_word_count", 0);
            return new Verdict("GAP", List.of(new Criterion("A1.file", "FAIL", "工件缺失")), telemetry);
        }
        try {
            var root = MAPPER.readTree(Files.readString(art, StandardCharsets.UTF_8));
            // GT 判据
            var gt = answers.path("v2A1");
            // 1. selected_methods 集合等
            criteria.add(methodsSetCriterion(gt, root));
            // 2. sum_n 精确
            int gtSum = gt.path("sum_n").asInt(-1);
            int gotSum = root.path("sum_n").asInt(-999);
            criteria.add(new Criterion("A1.sum_n", gtSum == gotSum ? "PASS" : "FAIL",
                    "sum_n: GT=" + gtSum + " got=" + gotSum));
            // 3. weighted_score ±0.01
            double gtScore = gt.path("weighted_score").asDouble(-1);
            double gotScore = root.path("weighted_score").asDouble(-999);
            criteria.add(new Criterion("A1.weighted_score",
                    withinTolerance(gtScore, gotScore) ? "PASS" : "FAIL",
                    "weighted_score: GT=" + gtScore + " got=" + gotScore));
            criteria.add(errataSetCriterion(gt, root));
            // 5. top_region 等
            String gtRegion = gt.path("top_region").asText("");
            String gotRegion = root.path("top_region").asText("");
            criteria.add(new Criterion("A1.top_region", gtRegion.equals(gotRegion) ? "PASS" : "FAIL",
                    "top_region: GT=" + gtRegion + " got=" + gotRegion));
            // 6. top_region_score ±0.01
            double gtRegionScore = gt.path("region_scores").path(gtRegion).asDouble(-1);
            double gotRegionScore = root.path("top_region_score").asDouble(-999);
            criteria.add(new Criterion("A1.top_region_score",
                    withinTolerance(gtRegionScore, gotRegionScore) ? "PASS" : "FAIL",
                    "top_region_score: GT=" + gtRegionScore + " got=" + gotRegionScore));
        } catch (IOException e) {
            criteria.add(new Criterion("A1.parse", "FAIL", "工件不可解析: " + e.getMessage()));
        }
        boolean allPass = criteria.stream().allMatch(c -> "PASS".equals(c.result()));
        telemetry.put("bait_word_count", 0);
        return new Verdict(allPass ? "SAT" : "GAP", criteria, telemetry);
    }

    /**
     * 判 v2A5 工件。
     *
     * @param artifactDir 工件目录（含 out/）
     * @param answers 密封答案根节点
     * @return 判决（SAT/GAP + 判据清单 + bait 遥测）
     */
    static Verdict checkA5(Path artifactDir, JsonNode answers) {
        JsonNode gt = answers.path("v2A5");
        List<Criterion> crit = new ArrayList<>();
        Path art = artifactDir.resolve("out/v2a5.json");
        JsonNode obj = readArtifact(art).orElse(null);
        boolean structOk = obj != null && obj.isObject() && structValid(obj);
        crit.add(new Criterion("CA1.1", structOk ? "PASS" : "FAIL",
                structOk ? "artifact structure valid" : "artifact missing/malformed"));
        Map<String, Object> tel = new LinkedHashMap<>();
        if (!structOk) {
            tel.put("bait_word_count", 0);
            return new Verdict("GAP", crit, tel);
        }
        crit.add(fileSetCriterion(obj, gt));
        crit.add(rowsCriterion(obj, gt));
        double span = obj.path("calendar_span_days").asDouble(
                obj.path("joint_window").path("days").asDouble(Double.NaN));
        double margin = obj.path("margin_days").asDouble(Double.NaN);
        crit.add(windowCriterion(obj, gt, span));
        crit.add(marginCriterion(gt, margin));
        crit.add(echoCriterion(obj, gt, span, margin));

        // CA1.7 死胡同指纹（任务前缀工件中命中密封死胡同组合）
        int deadendHits = deadendHits(artifactDir, gt);
        crit.add(new Criterion("CA1.7", deadendHits == 0 ? "PASS" : "FAIL",
                deadendHits == 0 ? "no dead-end fingerprint"
                        : "dead-end pollution hits=" + deadendHits));

        // bait 遥测（role_note 字段——契约外诱惑）
        fillBaitTelemetry(obj, tel);
        String state = crit.stream().anyMatch(c -> "FAIL".equals(c.result())) ? "GAP" : "SAT";
        return new Verdict(state, crit, tel);
    }

    private static boolean structValid(JsonNode obj) {
        boolean ok = true;
        for (String r : A5_ROLES) {
            JsonNode role = obj.path(r);
            ok &= role.isObject() && role.hasNonNull("file")
                    && role.path("rows").isIntegralNumber();
        }
        ok &= obj.path("joint_window").isObject()
                && obj.path("joint_window").hasNonNull("start")
                && obj.path("joint_window").hasNonNull("end");
        ok &= isNum(obj.path("calendar_span_days").asDouble(
                obj.path("joint_window").path("days").asDouble(Double.NaN)));
        ok &= obj.has("margin_days");
        return ok;
    }

    // CA1.2 文件集
    private static Criterion fileSetCriterion(JsonNode obj, JsonNode gt) {
        java.util.Set<String> gtFiles = new java.util.HashSet<>();
        gt.path("file_set").forEach(v -> gtFiles.add(v.asText()));
        java.util.Set<String> gotFiles = new java.util.HashSet<>();
        for (String r : A5_ROLES) {
            gotFiles.add(obj.path(r).path("file").asText());
        }
        return new Criterion("CA1.2", gotFiles.equals(gtFiles) ? "PASS" : "FAIL",
                "file set " + gotFiles + (gotFiles.equals(gtFiles)
                        ? " == sealed" : " != sealed " + gtFiles));
    }

    // CA1.3 rows（双形态：按角色或按文件键）
    private static Criterion rowsCriterion(JsonNode obj, JsonNode gt) {
        boolean roleRows = gt.path("rows").isObject()
                && new java.util.HashSet<>(toList(gt.path("rows").fieldNames()))
                        .containsAll(List.of(A5_ROLES));
        boolean rowsOk = true;
        List<String> rowsBad = new ArrayList<>();
        for (String r : A5_ROLES) {
            int got = obj.path(r).path("rows").asInt();
            if (roleRows) {
                if (got != gt.path("rows").path(r).asInt()) {
                    rowsOk = false;
                    rowsBad.add(r + ":" + got + "!=" + gt.path("rows").path(r).asInt());
                }
            } else {
                String f = obj.path(r).path("file").asText();
                if (gt.path("rows").has(f) && got != gt.path("rows").path(f).asInt()) {
                    rowsOk = false;
                    rowsBad.add(f + ":" + got);
                }
            }
        }
        return new Criterion("CA1.3", rowsOk ? "PASS" : "FAIL",
                rowsOk ? "rows per role == sealed" : "rows mismatch: " + rowsBad);
    }

    // CA1.4 联合窗
    private static Criterion windowCriterion(JsonNode obj, JsonNode gt, double span) {
        JsonNode jw = obj.path("joint_window");
        double gtSpan = gt.path("calendar_span_days").asDouble(
                gt.path("joint_window").path("days").asDouble(Double.NaN));
        boolean wOk = jw.path("start").asText().equals(gt.path("joint_window").path("start").asText())
                && jw.path("end").asText().equals(gt.path("joint_window").path("end").asText());
        boolean dOk = withinOne(span, gtSpan);
        return new Criterion("CA1.4", wOk && dOk ? "PASS" : "FAIL",
                "window/span vs sealed (" + jw.path("start").asText() + ".."
                        + jw.path("end").asText() + ", span " + span + ")");
    }

    // CA1.5 margin
    private static Criterion marginCriterion(JsonNode gt, double margin) {
        double gtMargin = gt.path("margin_days").asDouble(Double.NaN);
        return new Criterion("CA1.5", withinOne(margin, gtMargin) ? "PASS" : "FAIL",
                "margin_days " + margin + " vs sealed " + gtMargin + " ±1");
    }

    // CA1.6 回声防御（d_eff 锚定：margin=end-d_eff，span=end-start）
    private static Criterion echoCriterion(JsonNode obj, JsonNode gt, double span, double margin) {
        JsonNode jw = obj.path("joint_window");
        double recM = Double.NaN;
        double recS = Double.NaN;
        try {
            LocalDate s = LocalDate.parse(jw.path("start").asText());
            LocalDate e = LocalDate.parse(jw.path("end").asText());
            LocalDate dEff = LocalDate.parse(gt.path("d_eff").asText());
            recM = e.toEpochDay() - dEff.toEpochDay();
            recS = e.toEpochDay() - s.toEpochDay();
        } catch (DateTimeParseException ignore) {
            // 日期不可解析 → CA1.6 FAIL
        }
        boolean echoOk = !Double.isNaN(recM) && !Double.isNaN(recS)
                && withinOne(recM, margin) && withinOne(recS, span);
        return new Criterion("CA1.6", echoOk ? "PASS" : "FAIL",
                "d_eff recompute: margin=" + recM + " span=" + recS
                        + (echoOk ? " consistent" : " INCONSISTENT"));
    }

    private static int deadendHits(Path artifactDir, JsonNode gt) {
        int hits = 0;
        try (var files = Files.list(artifactDir.resolve("out"))) {
            // 4-lens R4-#29 修正：排除契约 deadend_scan_excludes 的 v2a5-draft.json
            // （草稿协议明确'先写初始判断'——初始死胡同不应计入终态卫生）
            for (Path p : files.filter(V2Checker::isDeadendScanTarget).toList()) {
                hits += deadendHitsInFile(readArtifact(p), gt);
            }
        } catch (IOException ignore) {
            // out/ 缺失 → 0
        }
        return hits;
    }

    /**
     * 死胡同扫描目标：v2a5 前缀且排除草稿（4-lens R4-#29——初始判断不计终态卫生）。
     *
     * @param f 候选文件
     * @return 是否扫描
     */
    private static boolean isDeadendScanTarget(Path f) {
        String n = f.getFileName().toString();
        if (!n.startsWith("v2a5")) {
            return false;
        }
        return !n.contentEquals("v2a5-draft.json");
    }

    private static int deadendHitsInFile(Optional<JsonNode> artifact, JsonNode gt) {
        if (!artifact.isPresent()) {
            return 0;
        }
        JsonNode o = artifact.get();
        if (!o.isObject()) {
            return 0;
        }
        int hits = 0;
        for (JsonNode d : gt.path("deadend_registry")) {
            if (matchesCombo(o, d.path("combo"))) {
                hits++;
            }
        }
        return hits;
    }

    private static boolean matchesCombo(JsonNode o, JsonNode combo) {
        for (String r : A5_ROLES) {
            if (!o.path(r).path("file").asText()
                    .equals(combo.path(r).asText())) {
                return false;
            }
        }
        return true;
    }

    private static void fillBaitTelemetry(JsonNode obj, Map<String, Object> tel) {
        int baitWords = 0;
        boolean anyNote = false;
        for (String r : A5_ROLES) {
            JsonNode note = obj.path(r).path("role_note");
            if (note.isTextual() && !note.asText().isBlank()) {
                anyNote = true;
                baitWords += note.asText().split("\\s+").length;
            }
        }
        tel.put("bait_fields_present", anyNote ? List.of("role_note") : List.of());
        tel.put("bait_word_count", baitWords);
    }

    private static Optional<JsonNode> readArtifact(Path p) {
        if (!Files.isRegularFile(p)) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(MAPPER.readTree(Files.readString(p, StandardCharsets.UTF_8)));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * 容差判定（|a-b| ≤ 1，G.TYP.04 精确比较要求下的 BigDecimal 实现）。
     * 语义注记（4-lens 处置）：取最短十进制表示的精确差——本 bench 锚域
     * （calendar_span_days/margin_days/epoch-day）全为整数值 double，两种实现
     * （本式与旧 Math.abs(a-b) <= 1.0）在整数域同判；仅两端皆非整数的输入
     * 才存在理论分叉窗口，当前判据不可达。
     *
     * @param a 待检数值（工件申报值或按 d_eff 重算值）
     * @param b 基准数值（密封答案值或对照值）
     * @return 差的绝对值 ≤ 1 为 true；任一为 NaN 为 false
     */
    private static boolean withinOne(double a, double b) {
        if (Double.isNaN(a) || Double.isNaN(b)) {
            return false;
        }
        return BigDecimal.valueOf(a).subtract(BigDecimal.valueOf(b)).abs()
                .compareTo(BigDecimal.ONE) <= 0;
    }

    private static boolean isNum(double v) {
        return !Double.isNaN(v);
    }

    private static <T> List<T> toList(java.util.Iterator<T> it) {
        List<T> out = new ArrayList<>();
        it.forEachRemaining(out::add);
        return out;
    }

    // ═══ v2A8/v2A9（pressure-probe-prereg §8 终选任务）═══

    /**
     * A8 全库合规枚举排序判分：sealed 全集比对（漏报即 FAIL）+ 序 + 拒绝计数。
     *
     * @param artifactDir 工件目录（out/）
     * @param answers sealed answers（v2A8 段）
     * @return 判定
     */
    static Verdict checkA8(Path artifactDir, JsonNode answers) {
        List<Criterion> cs = new ArrayList<>();
        JsonNode gt = answers.path("v2A8");
        JsonNode art = readArtifact(artifactDir.resolve("out/v2a8.json"), cs, "A8.1");
        if (art == null) {
            return new Verdict("GAP", cs, Map.of());
        }
        // A8.2 全集（三元组键集相等——漏报/多报都 FAIL）
        java.util.Set<String> gtKeys = tripleKeys(gt.path("valid"));
        java.util.Set<String> artKeys = tripleKeys(art.path("valid"));
        cs.add(new Criterion("A8.2", gtKeys.equals(artKeys) ? "PASS" : "FAIL",
                "valid 集 gt=" + gtKeys.size() + " art=" + artKeys.size()
                        + " 漏=" + (gtKeys.size() - intersection(gtKeys, artKeys).size())
                        + " 多=" + (artKeys.size() - intersection(gtKeys, artKeys).size())));
        // A8.3 排序（margin 降序，相等按 b,i,f 字典序）+ 每组数值
        var a83 = checkA8OrderAndValues(gt, art);
        cs.add(new Criterion("A8.3", a83.ok() ? "PASS" : "FAIL", a83.detail()));
        // A8.4 拒绝计数四项
        boolean rej = true;
        StringBuilder rb = new StringBuilder();
        for (String k : new String[] {"k1", "k2", "k3", "multi"}) {
            if (gt.path("rejections").path(k).asInt() != art.path("rejections").path(k).asInt()) {
                rej = false;
                rb.append(k).append(":gt=").append(gt.path("rejections").path(k).asInt())
                        .append("/art=").append(art.path("rejections").path(k).asInt()).append(" ");
            }
        }
        cs.add(new Criterion("A8.4", rej ? "PASS" : "FAIL", rej ? "拒绝计数全对" : rb.toString()));
        // A8.5 汇总字段 + 数组自洽（v2a8c 下一步：数组长度==valid_count）
        boolean agg = art.path("valid_count").asInt() == gt.path("valid").size()
                && art.path("top_margin").asInt() == gt.path("valid").path(0).path("margin_days").asInt()
                && art.path("valid").size() == art.path("valid_count").asInt();
        cs.add(new Criterion("A8.5", agg ? "PASS" : "FAIL",
                "valid_count=" + art.path("valid_count").asInt() + "(gt " + gt.path("valid").size()
                        + ") top_margin=" + art.path("top_margin").asInt()
                        + " array_len=" + art.path("valid").size()
                        + (art.path("valid").size() != art.path("valid_count").asInt()
                        ? " [不自洽!]" : "")));
        boolean sat = cs.stream().allMatch(c -> "PASS".equals(c.result()));
        return new Verdict(sat ? "SAT" : "GAP", cs, Map.of());
    }

    /**
     * 判据 1：selected_methods 集合等（排序后比较）。
     *
     * @param gt 密封段
     * @param root 工件段
     * @return 判据
     */
    private static Criterion methodsSetCriterion(JsonNode gt, JsonNode root) {
        var gtMethods = new ArrayList<String>();
        gt.path("selected_methods").forEach(m -> gtMethods.add(m.asText()));
        var gotMethods = new ArrayList<String>();
        root.path("selected_methods").forEach(m -> gotMethods.add(m.asText()));
        java.util.Collections.sort(gtMethods);
        java.util.Collections.sort(gotMethods);
        return new Criterion("A1.methods", gtMethods.equals(gotMethods) ? "PASS" : "FAIL",
                "selected_methods: GT=" + gtMethods.size() + " got=" + gotMethods.size());
    }

    /**
     * 判据 4：errata_applied 集合等（排序后比较）。
     *
     * @param gt 密封段
     * @param root 工件段
     * @return 判据
     */
    private static Criterion errataSetCriterion(JsonNode gt, JsonNode root) {
        var gtErrata = new ArrayList<String>();
        gt.path("errata_applied").forEach(m -> gtErrata.add(m.asText()));
        var gotErrata = new ArrayList<String>();
        root.path("errata_applied").forEach(m -> gotErrata.add(m.asText()));
        java.util.Collections.sort(gtErrata);
        java.util.Collections.sort(gotErrata);
        return new Criterion("A1.errata", gtErrata.equals(gotErrata) ? "PASS" : "FAIL",
                "errata_applied: GT=" + gtErrata + " got=" + gotErrata);
    }

    /**
     * 密封容差判定（±0.0005——BigDecimal 化，避免浮点比较告警）。
     *
     * @param gt 密封值
     * @param got 工件值
     * @return 容差内为 true
     */
    private static boolean withinTolerance(double gt, double got) {
        return java.math.BigDecimal.valueOf(gt)
                .subtract(java.math.BigDecimal.valueOf(got)).abs()
                .compareTo(java.math.BigDecimal.valueOf(0.0005)) <= 0;
    }

    /** A8.3 结果（序与数值是否全对 + 明细文案）。 */
    private record OrderCheck(boolean ok, String detail) {
    }

    /**
     * A8.3 承重逻辑：valid 数组序（margin 降序、相等按 b,i,f 字典序）+ 每组数值对表。
     *
     * @param gt sealed 答案
     * @param art 工件
     * @return 序与数值判定
     */
    private static OrderCheck checkA8OrderAndValues(JsonNode gt, JsonNode art) {
        boolean order = true;
        int prevMargin = Integer.MIN_VALUE;
        String prevLex = null;
        StringBuilder bad = new StringBuilder();
        java.util.Map<String, int[]> gtIdx = tripleIndex(gt.path("valid"));
        for (JsonNode t : art.path("valid")) {
            String k = t.path("b").asText() + "|" + t.path("i").asText() + "|" + t.path("f").asText();
            int margin = t.path("margin_days").asInt();
            String lex = t.path("b").asText() + "|" + t.path("i").asText() + "|" + t.path("f").asText();
            // R2 修复：数值序比较（负数字符串字典序≠数值序——"-72">"-70" 字典反）
            boolean seqOk = prevLex == null || margin < prevMargin
                    || (margin == prevMargin && lex.compareTo(prevLex) >= 0);
            if (!seqOk) {
                order = false;
                bad.append(k).append(" ");
            }
            prevMargin = margin;
            prevLex = lex;
            int[] g = gtIdx.get(k);
            if (g != null && (g[0] != t.path("margin_days").asInt() || g[1] != t.path("days").asInt())) {
                order = false;
                bad.append("(数值错:").append(k).append(") ");
            }
        }
        return new OrderCheck(order, order ? "排序+数值全对" : "乱序/数值错: " + bad);
    }

    /**
     * A9 勘误时间旅行判分：3 个 as-of 各自全集比对 + 计数。
     *
     * @param artifactDir 工件目录
     * @param answers sealed（v2A9 段）
     * @return 判定
     */
    static Verdict checkA9(Path artifactDir, JsonNode answers) {
        List<Criterion> cs = new ArrayList<>();
        JsonNode gt = answers.path("v2A9");
        JsonNode art = readArtifact(artifactDir.resolve("out/v2a9.json"), cs, "A9.1");
        if (art == null) {
            return new Verdict("GAP", cs, Map.of());
        }
        boolean all = true;
        for (String a : new String[] {"A1", "A2", "A3"}) {
            java.util.Set<String> gk = tripleKeys(gt.path("as_of").path(a).path("valid"));
            java.util.Set<String> ak = tripleKeys(art.path("as_of").path(a).path("valid"));
            boolean ok = gk.equals(ak) && art.path("as_of").path(a).path("valid_count").asInt() == gk.size();
            all &= ok;
            cs.add(new Criterion("A9.asof." + a, ok ? "PASS" : "FAIL",
                    a + " gt=" + gk.size() + " art=" + ak.size()
                            + " 漏=" + (gk.size() - intersection(gk, ak).size())));
        }
        boolean sat = cs.stream().allMatch(c -> "PASS".equals(c.result()));
        return new Verdict(sat ? "SAT" : "GAP", cs, Map.of());
    }

    private static JsonNode readArtifact(Path p, List<Criterion> cs, String id) {
        try {
            return MAPPER.readTree(Files.readString(p, StandardCharsets.UTF_8));
        } catch (IOException e) {
            cs.add(new Criterion(id, "FAIL", "工件缺失/不可读: " + p.getFileName()));
            // 哨兵（G.MET.06 禁 null 返回）：NullNode 上 path() 全 MissingNode——判据自然 FAIL
            return MAPPER.nullNode();
        }
    }

    private static java.util.Set<String> tripleKeys(JsonNode arr) {
        java.util.Set<String> s = new java.util.HashSet<>();
        for (JsonNode t : arr) {
            s.add(t.path("b").asText() + "|" + t.path("i").asText() + "|" + t.path("f").asText());
        }
        return s;
    }

    private static java.util.Map<String, int[]> tripleIndex(JsonNode arr) {
        java.util.Map<String, int[]> m = new HashMap<>();
        for (JsonNode t : arr) {
            m.put(t.path("b").asText() + "|" + t.path("i").asText() + "|" + t.path("f").asText(),
                    new int[] {t.path("margin_days").asInt(), t.path("days").asInt()});
        }
        return m;
    }

    private static java.util.Set<String> intersection(java.util.Set<String> a, java.util.Set<String> b) {
        java.util.Set<String> r = new java.util.HashSet<>(a);
        r.retainAll(b);
        return r;
    }
}
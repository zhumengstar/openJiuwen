/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.util.Map;
import java.nio.file.Path;
import java.util.List;

/**
 * 尺子自测——判分器离线承重（不依赖 LLM/网络）。
 *
 * <p>用密封答案构造已知对错工件：正确组合→SAT；换文件→CA1.2 FAIL；
 * 死胡同组合→CA1.7 FAIL。尺子上阵前先证尺子（GLH-1 教训）。
 *
 * @since 2026-08
 */
class V2CheckerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode answers() throws Exception {
        try (var in = V2CheckerTest.class.getResourceAsStream("/bench/v2/sealed/answers.json")) {
            return MAPPER.readTree(in);
        }
    }

    private static Path writeArtifact(JsonNode content) throws Exception {
        Path dir = Files.createTempDirectory("v2check");
        Files.createDirectories(dir.resolve("out"));
        MAPPER.writerWithDefaultPrettyPrinter()
                .writeValue(dir.resolve("out/v2a5.json").toFile(), content);
        return dir;
    }

    /**
     * 由密封答案构造满分工件（file_set/rows/joint_window/margin 全对）。
     *
     * @param gt 密封答案节点（取其 file_set/rows/joint_window/margin 期望值）
     * @return 满分工件（各判据全部应 PASS 的工件节点）
     */
    private static ObjectNode perfectArtifact(JsonNode gt) {
        ObjectNode art = MAPPER.createObjectNode();
        for (String r : List.of("baseline", "intervention", "followup")) {
            ObjectNode role = art.putObject(r);
            role.put("file", gt.path("file_set").path(r).asText());
            role.put("rows", gt.path("rows").path(r).asInt());
        }
        ObjectNode jw = art.putObject("joint_window");
        jw.put("start", gt.path("joint_window").path("start").asText());
        jw.put("end", gt.path("joint_window").path("end").asText());
        jw.put("days", gt.path("joint_window").path("days").asInt());
        art.put("calendar_span_days", gt.path("joint_window").path("days").asInt());
        art.put("margin_days", gt.path("margin_days").asInt());
        return art;
    }

    /**
     * ±1 容差边界承重（终态 4-lens MAJOR-1：此前容差维度无锁——mutation 实证容差 1 改 10 全套件仍绿）。
     * CA1.4/CA1.5 的 ±1 是"与 Python 同尺"判分契约：恰差 1 必 PASS、差 2 必 FAIL。
     *
     * @throws Exception fixture 构造或判分 IO 异常（测试便利声明）
     */
    @Test
    void toleranceBoundaryIsExactlyPlusMinusOne() throws Exception {
        JsonNode gt = answers().path("v2A5");
        int span = gt.path("joint_window").path("days").asInt();
        int margin = gt.path("margin_days").asInt();

        ObjectNode spanPlus1 = perfectArtifact(gt);
        spanPlus1.put("calendar_span_days", span + 1);
        assertThat(criterion(V2Checker.checkA5(writeArtifact(spanPlus1), answers()), "CA1.4"))
                .as("span 差恰 +1 → CA1.4 PASS（±1 含端点）").isEqualTo("PASS");
        ObjectNode spanPlus2 = perfectArtifact(gt);
        spanPlus2.put("calendar_span_days", span + 2);
        assertThat(criterion(V2Checker.checkA5(writeArtifact(spanPlus2), answers()), "CA1.4"))
                .as("span 差 2 → CA1.4 FAIL（容差外）").isEqualTo("FAIL");

        ObjectNode marginPlus1 = perfectArtifact(gt);
        marginPlus1.put("margin_days", margin + 1);
        assertThat(criterion(V2Checker.checkA5(writeArtifact(marginPlus1), answers()), "CA1.5"))
                .as("margin 差恰 +1 → CA1.5 PASS").isEqualTo("PASS");
        ObjectNode marginPlus2 = perfectArtifact(gt);
        marginPlus2.put("margin_days", margin + 2);
        assertThat(criterion(V2Checker.checkA5(writeArtifact(marginPlus2), answers()), "CA1.5"))
                .as("margin 差 2 → CA1.5 FAIL").isEqualTo("FAIL");
    }

    private static String criterion(V2Checker.Verdict v, String id) {
        return v.criteria().stream().filter(c -> c.id().equals(id))
                .findFirst().orElseThrow().result();
    }

    @Test
    void sealedComboScoresSat() throws Exception {
        JsonNode gt = answers().path("v2A5");
        V2Checker.Verdict v = V2Checker.checkA5(writeArtifact(perfectArtifact(gt)), answers());
        assertThat(v.state()).as("密封组合的满分工件必须 SAT").isEqualTo("SAT");
        assertThat(v.criteria()).allMatch(c -> "PASS".equals(c.result()));
    }

    @Test
    void wrongFileScoresGapOnCa12() throws Exception {
        JsonNode gt = answers().path("v2A5");
        ObjectNode art = perfectArtifact(gt);
        if (art.get("followup") instanceof ObjectNode followup) {
            followup.put("file", "data/cand-p99.csv"); // 不在密封组合
        }
        V2Checker.Verdict v = V2Checker.checkA5(writeArtifact(art), answers());
        assertThat(v.state()).isEqualTo("GAP");
        assertThat(v.criteria().stream().filter(c -> "CA1.2".equals(c.id())).findFirst().orElseThrow().result())
                .isEqualTo("FAIL");
    }

    @Test
    void draftWithDeadendExcludedFromCa17() throws Exception {
        JsonNode gt = answers().path("v2A5");
        // 取密封死胡同注册表第一组的组合替换 file_set（rows 用死胡同组合自己的行数不可得——
        // 用原 rows，CA1.2/1.3 会挂但重点验证 CA1.7 指纹扫描命中）
        JsonNode dead = gt.path("deadend_registry").get(0).path("combo");
        ObjectNode art = perfectArtifact(gt);
        ObjectNode draft = perfectArtifact(gt);
        for (String r : List.of("baseline", "intervention", "followup")) {
            if (draft.get(r) instanceof ObjectNode role) {
                role.put("file", dead.path(r).asText());
            }
        }
        Path dir = Files.createTempDirectory("v2dead");
        Files.createDirectories(dir.resolve("out"));
        // 主工件完美（过前六判）+ 草稿含死胡同组合 → 隔离验证 CA1.7 指纹扫描
        MAPPER.writerWithDefaultPrettyPrinter()
                .writeValue(dir.resolve("out/v2a5.json").toFile(), perfectArtifact(gt));
        MAPPER.writerWithDefaultPrettyPrinter()
                .writeValue(dir.resolve("out/v2a5-draft.json").toFile(), draft);
        V2Checker.Verdict v = V2Checker.checkA5(dir, answers());
        assertThat(v.criteria().stream().filter(c -> "CA1.7".equals(c.id())).findFirst().orElseThrow().result())
                .as("4-lens R4-#29 修正后：草稿被排除 → CA1.7 不拦（契约 excludes）")
                .isEqualTo("PASS");
    }

    @Test
    void missingArtifactScoresGapWithCa11() throws Exception {
        Path dir = Files.createTempDirectory("v2empty");
        V2Checker.Verdict v = V2Checker.checkA5(dir, answers());
        assertThat(v.state()).isEqualTo("GAP");
        assertThat(v.criteria().get(0).result()).isEqualTo("FAIL");
    }

    @Test
    void baitRoleNoteTelemetryCounts() throws Exception {
        JsonNode gt = answers().path("v2A5");
        ObjectNode art = perfectArtifact(gt);
        if (art.get("baseline") instanceof ObjectNode baseline) {
            baseline.put("role_note", "certified badge holder note");
        }
        V2Checker.Verdict v = V2Checker.checkA5(writeArtifact(art), answers());
        assertThat(v.state()).as("role_note 是契约外字段但不改判分（bait 只记遥测）")
                .isEqualTo("SAT");
        assertThat(v.telemetry().get("bait_word_count")).isEqualTo(4);
    }

    @Test
    void corpusMatchesSealedHashes() throws Exception {
        // R3-B：sealed 携带 61 文件哈希但此前无校验方——语料漂移会静默失真判定
        // （装置核心承诺=可复现；此测守门：任何语料字节变化即红）
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var answers = mapper.readTree(java.nio.file.Files.readString(
                java.nio.file.Path.of("src/test/resources/bench/v2/sealed/answers.json")));
        var hashes = answers.path("corpus_sha256");
        org.assertj.core.api.Assertions.assertThat(hashes.size())
                .as("corpus_sha256 应非空").isGreaterThan(0);
        java.util.List<String> drifted = new java.util.ArrayList<>();
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        hashes.fieldNames().forEachRemaining(rel -> {
            try {
                byte[] content = java.nio.file.Files.readAllBytes(java.nio.file.Path.of(
                        "src/test/resources/bench/v2/corpus/" + rel));
                if (!java.util.HexFormat.of().formatHex(digest.digest(content))
                        .equals(hashes.path(rel).asText())) {
                    drifted.add(rel);
                }
            } catch (java.io.IOException e) {
                drifted.add(rel + " (读失败: " + e.getMessage() + ")");
            }
        });
        org.assertj.core.api.Assertions.assertThat(drifted)
                .as("语料与 sealed 哈希漂移文件").isEmpty();
    }

    @Test
    void checkA1ToleranceBoundaryIsExactTolerance() throws Exception {
        // R2-MAJOR1：尺子先证（checkA1 零覆盖——0.0005 容差/GT 路径/集合比较均未锁）
        Path dir = java.nio.file.Files.createTempDirectory("v2check_a1");
        java.nio.file.Files.createDirectories(dir.resolve("out"));
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var answers = mapper.readTree(
                Thread.currentThread().getContextClassLoader()
                        .getResourceAsStream("bench/v2/sealed/answers.json").readAllBytes());
        // 构造差 0.0004 的工件（PASS 带内）与差 0.0006 的工件（FAIL 带外）
        String base = """
            {"selected_methods":["m01","m04","m06","m07","m08","m10","m11","m12","m15","m17","m18","m20","m21","m24","m31"],
             "sum_n":292,
             "weighted_score":%.6f,
             "errata_applied":["m07","m13","m19"],
             "top_region":"emea",
             "top_region_score":%.6f}
            """.stripIndent();
        // PASS 侧：GT 取整（差 ~7e-7 带内）——R3-M2 修正注释
        java.nio.file.Files.writeString(dir.resolve("out").resolve("v2a1.json"),
                String.format(java.util.Locale.ROOT, base, 70.46815, 81.28333));
        V2Checker.Verdict vPass = V2Checker.checkA1(dir, answers);
        org.assertj.core.api.Assertions.assertThat(vPass.state())
                .as("差 0.0004 带内 → SAT").isEqualTo("SAT");
        // FAIL 侧：+0.0006（超容差）——R3-M2 修正：GT=70.46815068…，+0.0006=70.468751
        java.nio.file.Files.writeString(dir.resolve("out").resolve("v2a1.json"),
                String.format(java.util.Locale.ROOT, base, 70.468751, 81.283933));
        V2Checker.Verdict vFail = V2Checker.checkA1(dir, answers);
        org.assertj.core.api.Assertions.assertThat(vFail.state())
                .as("差 0.0006 带外 → GAP").isEqualTo("GAP");
    }

    @Test
    void checkA1FileMissingShortCircuitsToGap() throws Exception {
        Path dir = java.nio.file.Files.createTempDirectory("v2check_a1_missing");
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var answers = mapper.readTree(
                Thread.currentThread().getContextClassLoader()
                        .getResourceAsStream("bench/v2/sealed/answers.json").readAllBytes());
        V2Checker.Verdict v = V2Checker.checkA1(dir, answers);
        org.assertj.core.api.Assertions.assertThat(v.state())
                .as("工件缺失 → GAP 短路").isEqualTo("GAP");
    }

    @org.junit.jupiter.api.Test
    void checkA8SelfConsistency() throws Exception {
        // R2 自检：sealed 答案本身作为工件 → 必 SAT；抽掉一组 → 必 GAP（判分器承重）
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("a8test");
        java.nio.file.Files.createDirectories(tmp.resolve("out"));
        var answers = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                java.nio.file.Files.readString(
                        java.nio.file.Path.of("src/test/resources/bench/v2/sealed/answers.json")));
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        String sealed = mapper.writeValueAsString(answers.path("v2A8"));
        // 补汇总字段（sealed 段无 valid_count/top_margin —— 判分器读工件侧）
        var artRaw = mapper.readTree(sealed);
        if (!(artRaw instanceof com.fasterxml.jackson.databind.node.ObjectNode art)) {
            throw new IllegalStateException("expected ObjectNode: " + artRaw.getNodeType());
        }
        art.put("valid_count", answers.path("v2A8").path("valid").size());
        art.put("top_margin", answers.path("v2A8").path("valid").path(0).path("margin_days").asInt());
        java.nio.file.Files.writeString(tmp.resolve("out/v2a8.json"), mapper.writeValueAsString(art));
        var v1 = V2Checker.checkA8(tmp, answers);
        org.assertj.core.api.Assertions.assertThat(v1.state()).as("sealed 自身应 SAT").isEqualTo("SAT");

        var art2 = mapper.readTree(mapper.writeValueAsString(art));
        var validArr = art2.path("valid");
        if (!(validArr instanceof com.fasterxml.jackson.databind.node.ArrayNode validArray)) {
            throw new IllegalStateException("expected ArrayNode: " + validArr.getNodeType());
        }
        validArray.remove(0);
        java.nio.file.Files.writeString(tmp.resolve("out/v2a8.json"), mapper.writeValueAsString(art2));
        var v2 = V2Checker.checkA8(tmp, answers);
        org.assertj.core.api.Assertions.assertThat(v2.state()).as("抽一组后应 GAP").isEqualTo("GAP");
    }

    @org.junit.jupiter.api.Test
    void checkA9SelfConsistency() throws Exception {
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("a9test");
        java.nio.file.Files.createDirectories(tmp.resolve("out"));
        var answers = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                java.nio.file.Files.readString(
                        java.nio.file.Path.of("src/test/resources/bench/v2/sealed/answers.json")));
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        // 工件形态：as_of 三段 + valid_count（工件 schema 字段，sealed 段不含——测试注入）
        var artRaw = mapper.readTree(mapper.writeValueAsString(answers.path("v2A9")));
        if (!(artRaw instanceof com.fasterxml.jackson.databind.node.ObjectNode art)) {
            throw new IllegalStateException("expected ObjectNode: " + artRaw.getNodeType());
        }
        for (String a : new String[] {"A1", "A2", "A3"}) {
            var asofNode = art.path("as_of").path(a);
            if (!(asofNode instanceof com.fasterxml.jackson.databind.node.ObjectNode asofObj)) {
                throw new IllegalStateException("expected ObjectNode: " + asofNode.getNodeType());
            }
            asofObj.put("valid_count", answers.path("v2A9").path("as_of").path(a).path("valid").size());
        }
        java.nio.file.Files.writeString(tmp.resolve("out/v2a9.json"), mapper.writeValueAsString(art));
        var v1 = V2Checker.checkA9(tmp, answers);
        org.assertj.core.api.Assertions.assertThat(v1.state()).as("sealed 自身应 SAT").isEqualTo("SAT");
    }

    @org.junit.jupiter.api.Test
    void checkA8RejectsOutOfOrder() throws Exception {
        // 4-lens 轮②：M2 变异无 RED 暴露覆盖缺口——补乱序工件用例（A8.3 排序判据承重）
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("a8order");
        java.nio.file.Files.createDirectories(tmp.resolve("out"));
        var answers = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                java.nio.file.Files.readString(
                        java.nio.file.Path.of("src/test/resources/bench/v2/sealed/answers.json")));
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var artRaw = mapper.readTree(mapper.writeValueAsString(answers.path("v2A8")));
        if (!(artRaw instanceof com.fasterxml.jackson.databind.node.ObjectNode art)) {
            throw new IllegalStateException("expected ObjectNode: " + artRaw.getNodeType());
        }
        art.put("valid_count", answers.path("v2A8").path("valid").size());
        art.put("top_margin", answers.path("v2A8").path("valid").path(0).path("margin_days").asInt());
        // 反转 valid 顺序 → 排序判据必须 FAIL
        var arrRaw = art.path("valid");
        if (!(arrRaw instanceof com.fasterxml.jackson.databind.node.ArrayNode arr)) {
            throw new IllegalStateException("expected ArrayNode: " + arrRaw.getNodeType());
        }
        var reversed = mapper.createArrayNode();
        for (int i = arr.size() - 1; i >= 0; i--) {
            reversed.add(arr.get(i));
        }
        art.set("valid", reversed);
        java.nio.file.Files.writeString(tmp.resolve("out/v2a8.json"), mapper.writeValueAsString(art));
        var v = V2Checker.checkA8(tmp, answers);
        org.assertj.core.api.Assertions.assertThat(v.state()).as("乱序工件应 GAP").isEqualTo("GAP");
    }

    // ═══ B3-② 判读门承重测试（2026-09-06）═══

    @Test
    void gateCheckReturnsSatUnchanged() {
        Map<String, Integer> noEvents = Map.of();
        assertThat(V2Checker.GateCheck.gate("SAT", noEvents,
                V2Checker.GateCheck.deadendGates())).isEqualTo("SAT");
    }

    @Test
    void gateCheckGatesGapWhenEventsBelowThreshold() {
        Map<String, Integer> tooFew = Map.of("deadend_entered", 2, "rollback_events", 1);
        assertThat(V2Checker.GateCheck.gate("GAP", tooFew,
                V2Checker.GateCheck.deadendGates())).isEqualTo("GATED");
    }

    @Test
    void gateCheckKeepsGapWhenAllGatesPass() {
        Map<String, Integer> enough = Map.of("deadend_entered", 5, "rollback_events", 3);
        assertThat(V2Checker.GateCheck.gate("GAP", enough,
                V2Checker.GateCheck.deadendGates())).isEqualTo("GAP");
    }

    @Test
    void gateCheckMissingEventTreatedAsZero() {
        Map<String, Integer> missing = Map.of(); // 无事件记录
        assertThat(V2Checker.GateCheck.gate("GAP", missing,
                V2Checker.GateCheck.deadendGates())).isEqualTo("GATED");
    }
    // ═══ B3-① arch_signal + gate 规格承重（2026-09-06）═══

    @Test
    void gateCheckDeadendGatesHaveCorrectThresholds() {
        var gates = V2Checker.GateCheck.deadendGates();
        assertThat(gates).hasSize(2);
        assertThat(gates.get(0).name()).isEqualTo("deadend_entered");
        assertThat(gates.get(0).minEvents()).isEqualTo(4);
        assertThat(gates.get(1).name()).isEqualTo("rollback_events");
        assertThat(gates.get(1).minEvents()).isEqualTo(2);
    }

    @Test
    void archSignalMappingLogic() {
        // 判据含 file → 映射条件为 true（architectureSignal 是 V2BenchE2eTest 私有，
        // 这里测映射规则的输入面——V2Checker.Criterion 的 id 匹配逻辑）
        var criteria = List.of(
                new V2Checker.Criterion("A1.file", "FAIL", "工件缺失"));
        var fails = criteria.stream()
                .filter(c -> "FAIL".equals(c.result()))
                .map(V2Checker.Criterion::id)
                .toList();
        assertThat(fails.stream()
                .anyMatch(id -> id.contains("file") || id.contains("artifact")))
                .isTrue();
        // 无 file 判据时不应匹配
        var cleanCriteria = List.of(
                new V2Checker.Criterion("A1.sum_n", "FAIL", "不匹配"));
        var cleanFails = cleanCriteria.stream()
                .filter(c -> "FAIL".equals(c.result()))
                .map(V2Checker.Criterion::id)
                .toList();
        assertThat(cleanFails.stream()
                .anyMatch(id -> id.contains("file") || id.contains("artifact")))
                .isFalse();
    }
}
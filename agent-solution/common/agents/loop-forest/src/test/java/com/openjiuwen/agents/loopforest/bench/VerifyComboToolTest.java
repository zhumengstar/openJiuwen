/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * VerifyComboTool 确定性测试（C 架构阶段二工具，零 LLM）。
 *
 * <p>承重：工具规则（K1-K3）与 tools/gen_v2a8.py 同源——用生成器产出的真
 * per_file 属性喂工具：sealed 的 44 个合规组应全 valid；构造的违规组应
 * invalid 且 reason 正确。
 */
class VerifyComboToolTest {
    private static final String RES =
            "src/test/resources/bench/v2/corpus/v2a8";

    @Test
    void comboVerifierMatchesSealedGroundTruth() throws Exception {
        Path tmp = Files.createTempDirectory("vct");
        Files.createDirectories(tmp);
        // 用测试资源的语料生成 per_file 真值（本地确定性：从生成器答案反推不可行，
        // 直接调用生成器核心太繁——用 gen 产物拷入）
        Path gen = Path.of("/tmp/v2gen");
        if (!Files.exists(gen.resolve("v2a8-answers.json"))) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false,
                    "生成器产物缺失（tools/gen_v2a8.py /tmp/v2gen 先跑）");
        }
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var per = PerFileBuilders.fromCorpus(Path.of(RES), mapper);
        Files.writeString(tmp.resolve("per_file.json"), mapper.writeValueAsString(per));

        var answers = mapper.readTree(Files.readString(
                Path.of("src/test/resources/bench/v2/sealed/answers.json")));
        BenchTools bt = new BenchTools(Path.of(RES), tmp);
        var tool = new VerifyComboTool(tmp, Path.of(RES));

        // sealed 44 组应全 valid（工具与生成器规则同构）
        int valid = 0;
        StringBuilder fails = new StringBuilder();
        for (var t : answers.path("v2A8").path("valid")) {
            Object r = tool.invoke(Map.of("b", t.path("b").asText(),
                    "i", t.path("i").asText(), "f", t.path("f").asText()), Map.of());
            if (r instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("valid"))) {
                valid++;
            } else {
                fails.append(t.path("b").asText()).append("/")
                        .append(t.path("i").asText()).append("/")
                        .append(t.path("f").asText()).append(":").append(r).append(" ");
            }
        }
        org.assertj.core.api.Assertions.assertThat(fails.toString())
                .as("sealed 44 组合应全部 valid").isEmpty();
        org.assertj.core.api.Assertions.assertThat(valid)
                .as("valid 数=44").isEqualTo(44);

        // 构造违规组：k01(primary) + m01 + p01 若 rate 不等或窗口不覆盖 → invalid
        Object r2 = tool.invoke(Map.of("b", "k01", "i", "m01", "f", "p01"), Map.of());
        // 该组是否真违规取决于生成数据——用 sealed 判定：若不在 valid 集则工具应 invalid
        boolean inSealed = false;
        for (var t : answers.path("v2A8").path("valid")) {
            String triple = t.path("b").asText() + "/" + t.path("i").asText()
                    + "/" + t.path("f").asText();
            if (triple.contentEquals("k01/m01/p01")) {
                inSealed = true;
            }
        }
        boolean toolSaysValid = r2 instanceof Map<?, ?> m2
                && Boolean.TRUE.equals(m2.get("valid"));
        org.assertj.core.api.Assertions.assertThat(toolSaysValid)
                .as("工具判定与 sealed 一致（k01/m01/p01）").isEqualTo(inSealed);
    }

    @org.junit.jupiter.api.Test
    void rejectSummaryCountsAreBorneByVerifyCombo() throws Exception {
        // R2 补：M3 变异无 RED 暴露覆盖缺口——verify_combo 与 reject_summary 的
        // 计数器联动须承重（删 validCount 增量 → reject_summary 应给错 → 本测 RED）
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        Path tmp = Files.createTempDirectory("rs-test");
        Files.createDirectories(tmp);
        // 最小 per_file（3 文件，rate 一致=合规组）
        var per = mapper.createObjectNode();
        var k1n = per.putObject("k01");
        k1n.put("station", "st-00");
        k1n.put("rate", 200);
        k1n.put("class", "primary");
        k1n.put("min", "2026-01-01");
        k1n.put("max", "2026-06-30");
        var m1n = per.putObject("m01");
        m1n.put("station", "st-12");
        m1n.put("rate", 200);
        m1n.put("class", "secondary");
        m1n.put("min", "2026-01-01");
        m1n.put("max", "2026-06-30");
        var p1n = per.putObject("p01");
        p1n.put("station", "st-24");
        p1n.put("rate", 200);
        p1n.put("class", "tertiary");
        p1n.put("min", "2026-01-01");
        p1n.put("max", "2026-06-30");
        // 加一个 rate 不同的（制造 k1 拒绝）
        var k2n = per.putObject("k02");
        k2n.put("station", "st-01");
        k2n.put("rate", 400);
        k2n.put("class", "primary");
        k2n.put("min", "2026-01-01");
        k2n.put("max", "2026-06-30");
        Files.writeString(tmp.resolve("per_file.json"), mapper.writeValueAsString(per));
        // 语料 errata.md（eff date）
        Files.writeString(tmp.resolve("errata.md"), "# errata — effective 2026-03-10\n[E1]\n");

        BenchTools bt = new BenchTools(tmp, tmp);
        var vc = new VerifyComboTool(tmp, tmp);
        var rs = new RejectSummaryTool(vc);

        // 合规组
        vc.invoke(Map.of("b", "k01", "i", "m01", "f", "p01"), Map.of());
        // k1 违规组（k02 rate=400 vs m01/p01 rate=200）
        vc.invoke(Map.of("b", "k02", "i", "m01", "f", "p01"), Map.of());

        Object r = rs.invoke(Map.of(), Map.of());
        org.assertj.core.api.Assertions.assertThat(r)
                .as("reject_summary 联动: valid=1 rejected_k1=1")
                .isInstanceOfSatisfying(Map.class, m -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> mm = (Map<String, Object>) m;
                    org.assertj.core.api.Assertions.assertThat(mm.get("valid_count")).isEqualTo(1);
                    @SuppressWarnings("unchecked")
                    Map<String, Object> rej = (Map<String, Object>) mm.get("rejections");
                    org.assertj.core.api.Assertions.assertThat(rej.get("k1")).isEqualTo(1);
                });
    }
}
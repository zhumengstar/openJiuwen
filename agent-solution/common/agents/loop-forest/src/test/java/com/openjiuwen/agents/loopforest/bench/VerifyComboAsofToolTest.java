/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * VerifyComboAsofTool 确定性测试（v2a9c 时态回滚承重）。
 *
 * <p>用生成器产出的真 per_file 喂工具，验证三个 as-of 的合规集与 sealed 全等。
 */
class VerifyComboAsofToolTest {
    private static final String RES =
            "src/test/resources/bench/v2/corpus/v2a9";

    @Test
    void asofVerifierMatchesSealedForAllThreeDates() throws Exception {
        Path tmp = Files.createTempDirectory("a9vt");
        Files.createDirectories(tmp);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        PerFileBuilders.writeTo(tmp, Path.of(RES), mapper);

        var answers = mapper.readTree(Files.readString(
                Path.of("src/test/resources/bench/v2/sealed/answers.json")));
        BenchTools bt = new BenchTools(tmp, Path.of(RES));
        var tool = new VerifyComboAsofTool(tmp, Path.of(RES));
        assertAllAsOfMatchSealed(answers, tool);
    }

    /**
     * 三个 as-of 各自的合规集与 sealed 全等断言。
     *
     * @param answers sealed 答案树
     * @param tool 待验工具
     * @throws Exception 工具调用失败
     */
    private static void assertAllAsOfMatchSealed(com.fasterxml.jackson.databind.JsonNode answers,
            com.openjiuwen.core.foundation.tool.Tool tool) throws Exception {
        for (String a : new String[] {"A1", "A2", "A3"}) {
            int validCount = 0;
            StringBuilder fails = new StringBuilder();
            for (var t : answers.path("v2A9").path("as_of").path(a).path("valid")) {
                Object r = tool.invoke(Map.of("b", t.path("b").asText(),
                        "i", t.path("i").asText(), "f", t.path("f").asText(),
                        "as_of", a), Map.of());
                if (r instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("valid"))) {
                    validCount++;
                } else {
                    fails.append(t.path("b").asText()).append("/")
                            .append(t.path("i").asText()).append("/")
                            .append(t.path("f").asText()).append(":").append(r).append(" ");
                }
            }
            org.assertj.core.api.Assertions.assertThat(fails.toString())
                    .as(a + " sealed 应全部 valid").isEmpty();
            int expected = answers.path("v2A9").path("as_of").path(a).path("valid").size();
            org.assertj.core.api.Assertions.assertThat(validCount)
                    .as(a + " valid 数").isEqualTo(expected);
        }
    }
}
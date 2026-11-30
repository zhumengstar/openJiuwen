/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.dd;

import com.openjiuwen.framework.quality.QualityGate;
import com.openjiuwen.framework.quality.rule.FieldRuleExecutor;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DdRuleExecutor 五类规则红绿测试 —— 评估对象 = 章正文段（SectionBodyUtil 按 ### 编号标题切段），
 * 规则形态与 controller 内存合成一致（field=章号驱动输入节点检索来源，section=段号定位正文）。
 */
class DdRuleExecutorTest {
    /** §5.1 正文恰好 10 个中文字（标题「行业风险分析」不计入段正文）。 */
    private static final String CH5 = """
        ## 第五章 综合信用风险分析
        ### 5.1 行业风险分析
        一二三四五六七八九十
        ### 5.2 经营与舆情风险
        经营风险、行业风险、舆情风险、股权结构风险均需关注。（来源：示例企业信息平台工商信息）
        ### 5.4 客户分类
        分类结果（优质类/潜在目标类/预警类/其他类）：潜在目标类。分类依据：风险中等。仅针对客户本身。
        """;

    private final DdRuleExecutor executor = new DdRuleExecutor();

    private Map<String, String> chapters() {
        return new LinkedHashMap<>(Map.of("ch5", CH5));
    }

    private static Map<String, Object> rule(String type, String section, List<Object> kv) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("type", type);
        r.put("field", "5");
        r.put("this_field", "5");  // controller 预置：输入节点只读章号检索来源，不让 analyzer 补 sectionId
        if (section != null) {
            r.put("section", section);
        }
        for (int i = 0; i + 1 < kv.size(); i += 2) {
            r.put(String.valueOf(kv.get(i)), kv.get(i + 1));
        }
        return r;
    }

    // ── word_count ──

    @Test
    void wordCountInRangePasses() {
        FieldRuleExecutor.RuleEval eval = executor.evaluateWithEvidence(
            rule("word_count", "5.1", Arrays.asList("min", 5, "max", 20)), Map.of(), chapters());
        assertTrue(eval.passed());
        assertEquals(10, eval.evidence().get("wordCount"));
        assertEquals(Boolean.TRUE, eval.evidence().get("fired"));
    }

    @Test
    void wordCountOutOfRangeFailsWithActual() {
        FieldRuleExecutor.RuleEval eval = executor.evaluateWithEvidence(
            rule("word_count", "5.1", Arrays.asList("min", 11, "max", 20,
                "fail_msg", "字数不在 11-20 区间")), Map.of(), chapters());
        assertFalse(eval.passed());
        assertTrue(eval.failMsg().contains("11-20"));
        assertTrue(eval.failMsg().contains("10"));
    }

    @Test
    void wordCountMissingSectionBodySkips() {
        FieldRuleExecutor.RuleEval eval = executor.evaluateWithEvidence(
            rule("word_count", "5.9", Arrays.asList("min", 5, "max", 20)), Map.of(), chapters());
        assertTrue(eval.passed());  // skip 执行语义=通过
        assertEquals("empty_field", eval.evidence().get("skipped"));
    }

    // ── key_points ──

    @Test
    void keyPointsPartialCoverageFailsListingMissing() {
        FieldRuleExecutor.RuleEval eval = executor.evaluateWithEvidence(
            rule("key_points", "5.2", Arrays.asList("key_points",
                List.of("经营风险", "行业风险", "股权结构风险", "财务造假风险"),
                "fail_msg", "要点未覆盖")), Map.of(), chapters());
        assertFalse(eval.passed());
        assertEquals(List.of("财务造假风险"), eval.evidence().get("missing"));
        assertEquals(3, ((List<?>) eval.evidence().get("covered")).size());
    }

    @Test
    void keyPointsFullCoveragePasses() {
        FieldRuleExecutor.RuleEval eval = executor.evaluateWithEvidence(
            rule("key_points", "5.2", Arrays.asList("key_points", List.of("经营风险", "示例企业信息平台"))),
            Map.of(), chapters());
        assertTrue(eval.passed());
        assertEquals(Boolean.TRUE, eval.evidence().get("fired"));
    }

    // ── source_annotation ──

    @Test
    void sourceAnnotationPresentPasses() {
        FieldRuleExecutor.RuleEval eval = executor.evaluateWithEvidence(
            rule("source_annotation", "5.2", Arrays.asList()), Map.of(), chapters());
        assertTrue(eval.passed());
        assertEquals(1, eval.evidence().get("annotationCount"));
    }

    @Test
    void sourceAnnotationAbsentFails() {
        FieldRuleExecutor.RuleEval eval = executor.evaluateWithEvidence(
            rule("source_annotation", "5.1", Arrays.asList("fail_msg", "段落缺少来源标注")), Map.of(), chapters());
        assertFalse(eval.passed());
        assertEquals(0, eval.evidence().get("annotationCount"));
    }

    // ── citation_density（章级：整章正文） ──

    @Test
    void citationDensityPassesWhenAboveThreshold() {
        FieldRuleExecutor.RuleEval eval = executor.evaluateWithEvidence(
            rule("citation_density", null, Arrays.asList("min_density", 0.5)), Map.of(), chapters());
        assertTrue(eval.passed());
        double expected = (double) countSources(CH5) * 1000.0 / QualityGate.countChineseChars(CH5);
        assertEquals(expected, (double) eval.evidence().get("density"), 0.01);
        assertEquals(countSources(CH5), eval.evidence().get("sourceCount"));
    }

    @Test
    void citationDensityFailsWhenBelowThreshold() {
        FieldRuleExecutor.RuleEval eval = executor.evaluateWithEvidence(
            rule("citation_density", null, Arrays.asList("min_density", 99999.0)), Map.of(), chapters());
        assertFalse(eval.passed());
        assertTrue(eval.failMsg().contains("99999"));
    }

    // ── min_total_words（章级） ──

    @Test
    void minTotalWordsFailsWhenChapterTooShort() {
        FieldRuleExecutor.RuleEval eval = executor.evaluateWithEvidence(
            rule("min_total_words", null, Arrays.asList("min", 1000, "fail_msg", "全章字数不足 1000")),
            Map.of(), chapters());
        assertFalse(eval.passed());
        assertEquals(QualityGate.countChineseChars(CH5), eval.evidence().get("wordCount"));
    }

    @Test
    void minTotalWordsPassesWhenAbove() {
        FieldRuleExecutor.RuleEval eval = executor.evaluateWithEvidence(
            rule("min_total_words", null, Arrays.asList("min", 1)), Map.of(), chapters());
        assertTrue(eval.passed());
    }

    // ── forbidden（章级） ──

    @Test
    void forbiddenHitFailsListingTerms() {
        String ch = "## 第五章\n### 5.3 区域环境\n综合判断后给予授信建议，并出具信用评级与风险评级。\n";
        FieldRuleExecutor.RuleEval eval = executor.evaluateWithEvidence(
            rule("forbidden", null, Arrays.asList("forbidden", List.of("授信建议", "信用评级", "风险评级"))),
            Map.of(), new LinkedHashMap<>(Map.of("ch5", ch)));
        assertFalse(eval.passed());
        assertEquals(List.of("授信建议", "信用评级", "风险评级"), eval.evidence().get("hits"));
    }

    @Test
    void forbiddenCleanPasses() {
        FieldRuleExecutor.RuleEval eval = executor.evaluateWithEvidence(
            rule("forbidden", null, Arrays.asList("forbidden", List.of("授信建议", "信用评级"))),
            Map.of(), chapters());
        assertTrue(eval.passed());
        assertTrue(((List<?>) eval.evidence().get("hits")).isEmpty());
    }

    // ── 诚实跳过 ──

    @Test
    void missingChapterContentSkipsHonest() {
        FieldRuleExecutor.RuleEval eval = executor.evaluateWithEvidence(
            rule("word_count", "5.1", Arrays.asList("min", 5, "max", 20)), Map.of(), Map.of());
        assertTrue(eval.passed());
        assertEquals("empty_field", eval.evidence().get("skipped"));
        assertTrue(String.valueOf(eval.evidence().get("skipReason")).contains("ch5"));
    }

    @Test
    void unknownTypeSkipsHonest() {
        FieldRuleExecutor.RuleEval eval = executor.evaluateWithEvidence(
            rule("word_range_legacy", "5.1", Arrays.asList()), Map.of(), chapters());
        assertTrue(eval.passed());
        assertEquals("unknown_type", eval.evidence().get("skipped"));
    }

    @Test
    void nullRuleSkipsHonest() {
        FieldRuleExecutor.RuleEval eval = executor.evaluateWithEvidence(null, Map.of(), chapters());
        assertTrue(eval.passed());
        assertEquals("null_input", eval.evidence().get("skipped"));
    }

    // ── helpers ──

    private static int countSources(String content) {
        return (int) QualityGate.SOURCE_PATTERN.matcher(content).results().count();
    }
}

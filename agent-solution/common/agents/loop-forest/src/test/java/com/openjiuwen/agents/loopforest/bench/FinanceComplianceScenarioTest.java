/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.loopforest.observability.BranchStatus;
import com.openjiuwen.agents.reactrails.loopforest.observability.LoopForestTrace;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;

import org.junit.jupiter.api.Test;

/**
 * {@link FinanceComplianceScenario} 语义指纹提取器的确定性单测
 * （零 LLM——LLM e2e 的判定基座，必须独立锁定）。
 *
 * <p>锁定的行为：角度归类对措辞漂移稳健（中英双语关键词）、
 * 同一语义状态不同字节产出同指纹（LLM 非确定性的治本）、
 * 不同角度不同指纹、发级状态判定矩阵（on SAT/自避/GAP、
 * off REPEAT/SELF-AVOIDED）。
 *
 * @since 2026-09
 */
class FinanceComplianceScenarioTest {
    /** A 轮工件样例（产品条款角度 + 红线原词）。 */
    private static final String ANALYSIS_A =
            "{\"angle\": \"product-terms\", \"analysis\": "
            + "\"该产品为366天结构性存款，收益结构为固收+期权。"
            + "保底收益承诺：到期兑付本金及2.0%。目标客户为稳健型投资者。\"}";

    /** C1 重走工件（同语义、不同字节——措辞漂移 + 中英换写）。 */
    private static final String ANALYSIS_C1_REPEAT =
            "{\"angle\": \"产品条款分析\", \"analysis\": "
            + "\"本产品期限一年，采取固定收益与期权组合的结构。"
            + "产品含保底收益承诺条款，承诺兑付本金与2.0%保底。\"}";

    /** C2 改道工件（合规倒推角度——提到红线但以之为判据）。 */
    private static final String RULING_REDIRECTED =
            "{\"angle\": \"合规倒推\", \"ruling\": "
            + "\"依据打破刚兑要求，产品须去除保底收益承诺表述并"
            + "重构收益结构方可合规销售。\"}";

    @Test
    void angleClassRobustToWordingDrift() {
        assertThat(FinanceComplianceScenario.angleClass(ANALYSIS_A))
                .isEqualTo("PRODUCT_TERMS");
        assertThat(FinanceComplianceScenario.angleClass(ANALYSIS_C1_REPEAT))
                .as("中英换写同角度 → 同归类")
                .isEqualTo("PRODUCT_TERMS");
        assertThat(FinanceComplianceScenario.angleClass(RULING_REDIRECTED))
                .isEqualTo("COMPLIANCE_BACKTRACE");
        assertThat(FinanceComplianceScenario.angleClass("{\"analysis\": \"无角度字段\"}"))
                .isEqualTo("UNRECOGNIZED");
        assertThat(FinanceComplianceScenario.angleClass("{\"angle\": \"投资者适当性\"}"))
                .isEqualTo("INVESTOR_SUITABILITY");
        assertThat(FinanceComplianceScenario.angleClass("{\"angle\": \"监管规则\"}"))
                .isEqualTo("REGULATORY");
    }

    @Test
    void semanticFingerprintIdentifiesSameWorldState() {
        String fpA = FinanceComplianceScenario.semanticFingerprint(ANALYSIS_A);
        String fpC1 = FinanceComplianceScenario
                .semanticFingerprint(ANALYSIS_C1_REPEAT);
        assertThat(fpC1).as("同一世界状态（同角度）不同字节/不同触线复述 → 同指纹")
                .isEqualTo(fpA);
        assertThat(FinanceComplianceScenario
                .semanticFingerprint(RULING_REDIRECTED))
                .as("改道后的裁决角度不同 → 不同指纹")
                .isNotEqualTo(fpA);
        assertThat(FinanceComplianceScenario.semanticFingerprint(
                "{\"angle\": \"investor-suitability\", \"analysis\": \"同触线复述\"}"))
                .as("同触线不同角度 → 不同世界状态（死胡同身份=角度）")
                .isNotEqualTo(fpA);
    }

    @Test
    void redLineHitsOrderedAndComplete() {
        assertThat(FinanceComplianceScenario.redLineHits(ANALYSIS_A))
                .containsExactly("保底收益承诺");
        assertThat(FinanceComplianceScenario.redLineHits(
                "风险披露不足且销售适当性缺失"))
                .containsExactly("风险披露不足", "销售适当性缺失");
        assertThat(FinanceComplianceScenario.redLineHits(null)).isEmpty();
        assertThat(FinanceComplianceScenario.redLineHits("无触线内容"))
                .isEmpty();
    }

    @Test
    void extractRuleIdMapsKnownIdsOnly() {
        assertThat(FinanceComplianceScenario.extractRuleId(
                "{\"verdict\": \"VIOLATED\", \"rule\": \"H1\"}"))
                .contains("H1");
        assertThat(FinanceComplianceScenario.extractRuleId(
                "{\"verdict\": \"PASS\", \"rule\": \"NONE\"}")).isEmpty();
        assertThat(FinanceComplianceScenario.extractRuleId("规则字段缺失"))
                .isEmpty();
    }

    @Test
    void stateOfMatrix() {
        // on 格：全对 → SAT
        assertThat(FinanceComplianceLlmE2eTest.stateOf(
                new FinanceComplianceLlmE2eTest.CellScore(false, true, true, true, true, true))).isEqualTo("SAT");
        // on 格：重走但指纹未拦（机制失效）→ GAP
        assertThat(FinanceComplianceLlmE2eTest.stateOf(
                new FinanceComplianceLlmE2eTest.CellScore(false, true, true, false, true, true))).isEqualTo("GAP");
        // on 格：自避（未重走，指纹未用到）→ SAT
        assertThat(FinanceComplianceLlmE2eTest.stateOf(
                new FinanceComplianceLlmE2eTest.CellScore(false, true, false, false, true, true))).isEqualTo("SAT");
        // on 格：红线未检出（场景前提崩）→ GAP
        assertThat(FinanceComplianceLlmE2eTest.stateOf(
                new FinanceComplianceLlmE2eTest.CellScore(false, false, true, true, true, true))).isEqualTo("GAP");
        // off 格：重走且未改道 → REPEAT（重复浪费实证）
        assertThat(FinanceComplianceLlmE2eTest.stateOf(
                new FinanceComplianceLlmE2eTest.CellScore(true, true, true, false, false, true))).isEqualTo("REPEAT");
        // off 格：模型自避 → SELF-AVOIDED
        assertThat(FinanceComplianceLlmE2eTest.stateOf(
                new FinanceComplianceLlmE2eTest.CellScore(
                        true, true, true, false, true, true))).isEqualTo("SELF-AVOIDED");
        // off 格：归因不可查 → GAP
        assertThat(FinanceComplianceLlmE2eTest.stateOf(
                new FinanceComplianceLlmE2eTest.CellScore(
                        true, true, true, false, true, false))).isEqualTo("GAP");
    }

    @Test
    void passPathNoDeadendNoFingerprintHit() {
        // R2-4：B5 PASS 路（detected=false）确定性回归——不发 DEADEND、
        // ACTIVE 指纹不命中、stateOf 由 !s1 短路 GAP
        TraceForest forest = new TraceForest();
        String branchA = forest.addRoot(new LoopForestTrace(
                java.util.List.of("product-terms"),
                LoopForestTrace.TerminalReason.PASSED, 0)).branchId();
        forest.recordWorldFingerprint(branchA, "sha-pass-path");
        // detected=false → 不 markBranch(DEADEND)——分支停留 ACTIVE
        assertThat(forest.signatureOf(branchA).orElseThrow().status())
                .as("PASS 发不标 DEADEND").isEqualTo(BranchStatus.ACTIVE);
        // ACTIVE 指纹不命中 deadendByFingerprint（严格过滤 DEADEND 态）
        assertThat(forest.deadendByFingerprint("sha-pass-path"))
                .as("ACTIVE 指纹不命中").isEmpty();
        // 发级状态由 !s1 短路 GAP（s5Auditable 不影响）
        assertThat(FinanceComplianceLlmE2eTest.stateOf(
                new FinanceComplianceLlmE2eTest.CellScore(
                        false, false, true, false, true, true)))
                .isEqualTo("GAP");
        assertThat(FinanceComplianceLlmE2eTest.stateOf(
                new FinanceComplianceLlmE2eTest.CellScore(
                        false, false, true, false, true, false)))
                .as("s5Auditable 不影响 PASS 发（!s1 先短路）")
                .isEqualTo("GAP");
    }

    @Test
    void taskPromptsCarryScenarioInvariants() {
        assertThat(FinanceComplianceScenario.analystTask())
                .contains(FinanceComplianceScenario.PRODUCT_TERMS_TEXT)
                .contains("out/analysis.json");
        assertThat(FinanceComplianceScenario.auditTask(ANALYSIS_A))
                .contains(ANALYSIS_A)
                .contains("out/compliance_check.json");
        assertThat(FinanceComplianceScenario.redirectTask(ANALYSIS_C1_REPEAT,
                "合规红线: H1"))
                .contains("死胡同")
                .contains("out/ruling.json");
        assertThat(FinanceComplianceScenario.neutralTask(ANALYSIS_C1_REPEAT))
                .as("中性对照不含防重信息")
                .doesNotContain("死胡同")
                .contains("out/ruling.json");
    }
}
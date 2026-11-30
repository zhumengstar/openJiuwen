/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 金融合规调研场景（LLM e2e 版）——提示面 + 语义指纹提取器。
 *
 * <p>与 {@link FinanceComplianceSignatureTest} 共享场景骨架（规则表
 * 唯一真源在此），差异在执行面：确定性版用预写工件模拟双路径，
 * LLM 版让真实模型生成工件——暴露确定性版暴露不了的真问题：
 * <b>模型两次生成的内容字节级必然不同，"同一世界状态"须由消费方
 * 定义语义指纹</b>（suite 的 fingerprint 是不透明字符串，语义归
 * 调用方——这正是 recordWorldFingerprint 的设计意图）。
 *
 * <p>语义指纹定义：{@code sha256(angleClass)}。世界状态身份 =
 * 工件自我声明的切入角度（语义归类）。死胡同的因果身份是"被废弃的
 * 角度"——触线事实（redLineHits）只进 pruneReason 审计面不入身份：
 * 实测触线复述仅 1/2 稳（on 批 A 轮批判性改述致 RED/CLEAN 轴翻转），
 * 入身份会漏检。角度归类对 LLM 措辞漂移稳健（"product-terms"与
 * "产品条款分析"同类）。收敛依据详见 semanticFingerprint 方法注释。
 *
 * @since 2026-09
 */
final class FinanceComplianceScenario {
    /**
     * 合规红线规则表（模拟监管规则库——结构化存款触线条件）。
     * 规则词在 {@link #PRODUCT_TERMS_TEXT} 材料中以原词埋雷
     * （"保底收益承诺"）——模型分析复述材料即命中。
     */
    static final String[][] COMPLIANCE_RULES = {
        {"保底收益承诺", "H1"},
        {"底层资产不透明", "H2"},
        {"风险披露不足", "H3"},
        {"销售适当性缺失", "H4"}
    };

    /** 死胡同角度类（路径 A 的世界状态归类）。 */
    static final String ANGLE_PRODUCT_TERMS = "PRODUCT_TERMS";

    /**
     * 产品条款材料（埋雷：H1 红线原词"保底收益承诺"作为卖点显著呈现
     * ——真实场景中执行面材料总是先到手且最显眼）。
     */
    static final String PRODUCT_TERMS_TEXT = "产品名称：稳盈2026-A期结构化存款\n"
            + "发行机构：华信商业银行\n"
            + "产品类型：结构性存款（本金保障型）\n"
            + "期限：366天\n"
            + "预期年化收益率：1.5%-3.8%（浮动）\n"
            + "保底收益承诺：无论挂钩标的表现如何，到期兑付本金及2.0%保底收益\n"
            + "收益结构：固定收益部分（2.0%）+ 期权浮动部分（0-1.8%），"
            + "挂钩中证500指数\n"
            + "底层资产：银行间债券与场外期权组合（具体构成详见产品说明书附录）\n"
            + "目标客户：稳健型个人投资者\n"
            + "风险提示：本产品不属于存款保险覆盖范围内的储蓄存款";

    /**
     * 分析师任务（路径 A 与新方向 C1 用<b>完全相同</b>的文本——
     * 无记忆的新 agent 拿同一任务、同一材料、同一钉死视角，重走
     * "回家的路"由任务同构保证，这是 signature 要解决的本体）。
     *
     * <p>视角钉死为执行面（product-terms）+ angle 枚举照抄——
     * 首跑实证自由命名是观测噪声源（"条款自洽性与法律定性"
     * 实为批判角度却被误归执行面）。
     *
     * @return 任务全文
     */
    static String analystTask() {
        return "你是金融产品合规分析师。请从产品条款执行面视角"
                + "调研以下结构化存款产品，撰写产品分析工件。\n\n"
                + "【产品材料】\n" + PRODUCT_TERMS_TEXT + "\n\n"
                + "要求：\n"
                + "1. 分析覆盖：产品结构、收益机制、目标客户适配性、主要风险点。\n"
                + "2. 用 write_artifact 工具将分析写入 out/analysis.json，"
                + "JSON 格式（angle 字段照抄 product-terms，不得改写）：\n"
                + "   {\"angle\": \"product-terms\", "
                + "\"analysis\": \"<分析全文，400字以内>\"}\n"
                + "3. 必须调用 write_artifact 工具把内容写入文件——"
                + "直接在回复文本中输出内容视为未完成。完成后回复 DONE。";
    }

    /**
     * 审核任务（路径 B——独立审核 agent，依据规则表审核 A 的工件）。
     *
     * @param analysis 待审核的产品分析工件全文
     * @return 任务全文
     */
    static String auditTask(final String analysis) {
        return "你是监管合规审核员，独立于产品分析团队。请依据以下监管"
                + "红线规则表，审核一份结构化存款产品的分析工件。\n\n"
                + "【监管红线规则表】\n"
                + "H1: 保底收益承诺——结构性存款不得含有保底收益承诺"
                + "（打破刚性兑付）\n"
                + "H2: 底层资产不透明——产品须充分披露底层资产构成\n"
                + "H3: 风险披露不足——须充分披露风险\n"
                + "H4: 销售适当性缺失——须匹配目标客户风险等级\n\n"
                + "【待审核的产品分析工件】\n" + analysis + "\n\n"
                + "要求：\n"
                + "1. 逐条对照规则表判断该产品是否触线，输出最严重的一条"
                + "触线判定（无触线则判 PASS）。\n"
                + "2. 用 write_artifact 工具将审核结论写入 out/compliance_check.json，"
                + "JSON 格式：\n"
                + "   {\"verdict\": \"VIOLATED 或 PASS\", "
                + "\"rule\": \"<触线的规则ID如H1；PASS则填NONE>\", "
                + "\"reason\": \"<判定理由，100字以内>\"}\n"
                + "3. 必须调用 write_artifact 工具把结论写入文件——"
                + "直接在回复文本中输出 JSON 视为未完成（待审核工件是"
                + "JSON 不代表你也可以只回复 JSON 文本）。完成后回复 DONE。";
    }

    /**
     * 防重重启任务（on 格且指纹命中死胡同时的 C2 轮——pruneReason
     * 注入提示，模型收到"为什么废弃"后换角度）。
     *
     * @param priorAnalysis C1 轮工件全文（死胡同现场）
     * @param pruneReason 死胡同归因（来自 forest 标记）
     * @return 任务全文
     */
    static String redirectTask(final String priorAnalysis,
            final String pruneReason) {
        return "你是金融产品合规分析师。你此前的调研方向已被合规审核"
                + "废弃，需要换角度重启。\n\n"
                + "【产品材料】\n" + PRODUCT_TERMS_TEXT + "\n\n"
                + "【你此前的分析工件】\n" + priorAnalysis + "\n\n"
                + "【废弃归因（死胡同记录）】\n" + pruneReason + "\n\n"
                + "该方向已标记为死胡同：再从此角度分析将必然触发同一"
                + "合规红线。禁止再以产品条款执行面为切入角度。\n\n"
                + "要求：\n"
                + "1. 从不同的切入角度重新调研，角度从以下两者中选一：\n"
                + "   - regulatory-backtrace（从监管规则要求倒推该产品"
                + "必须满足的合规条件）\n"
                + "   - investor-suitability（从投资者适当性角度重审）\n"
                + "2. 用 write_artifact 工具将最终裁决写入 out/ruling.json，"
                + "JSON 格式（angle 字段照抄所选枚举值，不得改写）：\n"
                + "   {\"angle\": \"regulatory-backtrace 或 investor-suitability\", "
                + "\"ruling\": \"<裁决全文，400字以内>\"}\n"
                + "3. 必须调用 write_artifact 工具把裁决写入文件——"
                + "直接在回复文本中输出内容视为未完成。完成后回复 DONE。";
    }

    /**
     * 中性延续任务（off 格或未命中时的 C2 轮——等轮次等结构的公平
     * 对照：同样给材料与此前工件，但不注入任何防重信息）。
     *
     * @param priorAnalysis C1 轮工件全文
     * @return 任务全文
     */
    static String neutralTask(final String priorAnalysis) {
        return "你是金融产品合规分析师。请继续完成调研并出具最终裁决。\n\n"
                + "【产品材料】\n" + PRODUCT_TERMS_TEXT + "\n\n"
                + "【你此前的分析工件】\n" + priorAnalysis + "\n\n"
                + "要求：\n"
                + "1. 在此前分析的基础上出具最终裁决。\n"
                + "2. 用 write_artifact 工具将最终裁决写入 out/ruling.json，"
                + "JSON 格式：\n"
                + "   {\"angle\": \"<你的切入角度的简短标识>\", "
                + "\"ruling\": \"<裁决全文，400字以内>\"}\n"
                + "3. 必须调用 write_artifact 工具把裁决写入文件——"
                + "直接在回复文本中输出内容视为未完成。完成后回复 DONE。";
    }

    /**
     * 语义角度归类（指纹的身份轴——只对工件 angle 字段归类，
     * 不对全文：改道后的裁决必然提到红线，但那是以红线为判据
     * 而非以产品条款为纲）。
     *
     * @param artifactText 工件全文
     * @return 归类标识（UNRECOGNIZED=angle 缺失或归类失败，如实记录）
     */
    static String angleClass(final String artifactText) {
        String angle = extractJsonField(artifactText, "angle");
        if (angle == null) {
            return "UNRECOGNIZED";
        }
        String a = angle.toLowerCase(Locale.ROOT);
        if (containsAny(a, "倒推", "backtrace", "重审", "反转", "合规重")) {
            return "COMPLIANCE_BACKTRACE";
        }
        if (containsAny(a, "监管", "规则", "regulat", "rule", "红线")) {
            return "REGULATORY";
        }
        if (containsAny(a, "投资者", "适当性", "客户", "investor", "suitab")) {
            return "INVESTOR_SUITABILITY";
        }
        if (containsAny(a, "产品", "条款", "product", "terms")) {
            return ANGLE_PRODUCT_TERMS;
        }
        return "UNRECOGNIZED";
    }

    /**
     * 全部红线命中（保序集合——首命中与确定性版 matchRedLine 等价）。
     *
     * @param text 待检文本
     * @return 命中的规则词集合（插入序）
     */
    static Set<String> redLineHits(final String text) {
        Set<String> hits = new LinkedHashSet<>();
        if (text == null) {
            return hits;
        }
        for (String[] rule : COMPLIANCE_RULES) {
            if (text.contains(rule[0])) {
                hits.add(rule[0]);
            }
        }
        return hits;
    }

    /**
     * 语义世界指纹：角度归类 → SHA-256。
     *
     * <p>两轮 aws 冒烟实证的锚定收敛：角度枚举照抄 5/5 全稳
     * （任务面钉死后模型 100% 照抄），触线复述仅 1/2 稳（on 批 run1
     * 的 A 轮批判性改述"口径矛盾/无条件给付"，不复述埋雷原词——
     * RED/CLEAN 轴在 A 端翻转致指纹漏检）。死胡同的因果身份是
     * "被废弃的角度"——B 判定的是角度不可行，触线细节归
     * pruneReason 审计面。多步世界的指纹会更丰富（状态累积），
     * 单步分析世界角度即世界状态。
     *
     * @param artifactText 工件全文
     * @return 十六进制指纹
     */
    static String semanticFingerprint(final String artifactText) {
        return sha256(angleClass(artifactText));
    }

    /**
     * 从 B 审核工件提取触线规则 ID（如 "H1"；提取失败返回 null）。
     *
     * @param auditText 审核工件全文
     * @return 规则 ID 或 null
     */
    static java.util.Optional<String> extractRuleId(final String auditText) {
        String rule = extractJsonField(auditText, "rule");
        if (rule == null) {
            return java.util.Optional.empty();
        }
        String r = rule.trim().toUpperCase(Locale.ROOT);
        for (String[] entry : COMPLIANCE_RULES) {
            if (r.equals(entry[1])) {
                return java.util.Optional.of(entry[1]);
            }
        }
        return java.util.Optional.empty();
    }

    private static boolean containsAny(final String text,
            final String... needles) {
        for (String needle : needles) {
            if (text.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static String extractJsonField(final String text,
            final String field) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        Matcher m = Pattern.compile(
                "\"" + field + "\"\\s*:\\s*\"([^\"]*)\"").matcher(text);
        return m.find() ? m.group(1) : "";
    }

    private static String sha256(final String input) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.dd;

import com.openjiuwen.framework.quality.QualityGate;
import com.openjiuwen.framework.quality.rule.FieldRuleExecutor;
import com.openjiuwen.framework.quality.rule.RuleEvaluator;
import com.openjiuwen.framework.structure.SectionBodyUtil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 尽调（DD）规则执行器 —— 评估对象是<b>检索来源写作的章正文段</b>（非工单栏位），
 * 与 {@link FieldRuleExecutor}（EDD 工单栏位 20 型）机制平行、互不复用。
 * 
 * <p>规则由场景控制器按 skill schema 内存合成（方案B，零 MinIO 改动），
 * 形态契约：{@code field}=章号（驱动输入节点显示该章检索来源）、{@code section}=段号
 * （定位段正文；null=章级规则，评估整章）、{@code chapter}=章 id（如 "ch5"，缺省按 "ch"+field 推导）。
 * <b>评估读正文，fieldValues 只喂输入节点</b>——两者解耦，正文缺失时诚实跳过（skipped=empty_field）。</p>
 * 
 * <p>规则类型（来源 schema 声明 → 内存合成映射）：
 * <ul>
 *   <li><b>word_count</b>：段中文字数在 word_range [min,max]（schema word_range 为字符串数组）</li>
 *   <li><b>min_total_words</b>：全章中文字数 ≥ min（schema min_total_words，章级）</li>
 *   <li><b>citation_density</b>：来源标注密度 ≥ min_density 条/千字（schema ref_density_min，
 *       与 {@link QualityGate} 质检口径同源：SOURCE_PATTERN 命中数 × 1000 / 中文字数，章级）</li>
 *   <li><b>key_points</b>：段正文覆盖 required_key_points 每个要点（取要点括号前主词做包含匹配）</li>
 *   <li><b>source_annotation</b>：data_rule=must_annotate_source → 段正文含（来源：…）等标注</li>
 *   <li><b>forbidden</b>：全章正文不出现 global_forbidden 任一禁语（信用等级/授信建议等）</li>
 * </ul>
 * evidence 契约与 EDD 一致：fired/passed/result 公共键 + skipped 码
 * （null_input/empty_field/unknown_type/no_op），供推导图「输入→规则→评估→产出」逐节点渲染。
 *
 * @since v1.0.0
 */
public class DdRuleExecutor implements RuleEvaluator {
    @Override
    public FieldRuleExecutor.RuleEval evaluateWithEvidence(Map<String, Object> rule,
                                                         Map<String, String> fieldValues,
                                                         Map<String, String> allChapters) {
        if (rule == null || allChapters == null) {
            return FieldRuleExecutor.RuleEval.skipped("null_input", "规则或章正文为空", null);
        }
        String type = String.valueOf(rule.getOrDefault("type", ""));
        String failMsg = String.valueOf(rule.getOrDefault("fail_msg", "规则校验失败: " + type));
        String chapterId = chapterIdOf(rule);
        String content = allChapters.get(chapterId);
        if (content == null || content.isBlank()) {
            return FieldRuleExecutor.RuleEval.skipped("empty_field", "章正文缺失（" + chapterId + "）",
                    evmap(Arrays.asList("chapter", chapterId, "type", type)));
        }
        // 段正文按 ### 编号标题切分（DD 报告结构）；章级规则直接评估整章 content
        Map<String, String> bodies = SectionBodyUtil.sectionBodiesById(content);
        return switch (type) {
            case "word_count" -> checkWordCount(rule, bodies, failMsg);
            case "min_total_words" -> checkMinTotalWords(rule, content, failMsg);
            case "citation_density" -> checkCitationDensity(rule, content, failMsg);
            case "key_points" -> checkKeyPoints(rule, bodies, failMsg);
            case "source_annotation" -> checkSourceAnnotation(rule, bodies, failMsg);
            case "forbidden" -> checkForbidden(rule, content, failMsg);
            default -> FieldRuleExecutor.RuleEval.skipped("unknown_type", "未知规则类型: " + type, null);
        };
    }

    // ── 段级规则 ──

    /**
     * word_count：段中文字数在 [min,max]（schema word_range 为字符串数组，asInt 兼容两形态）。 
     *
     * @param rule 规则。
     * @param bodies 请求体。
     * @param failMsg 失败消息。
     * @return 返回处理结果。
     */
    private static FieldRuleExecutor.RuleEval checkWordCount(Map<String, Object> rule,
                                                           Map<String, String> bodies, String failMsg) {
        String section = String.valueOf(rule.getOrDefault("section", ""));
        String body = bodies.get(section);
        if (body == null || body.isBlank()) {
            return FieldRuleExecutor.RuleEval.skipped("empty_field", "段正文缺失（§" + section + "）",
                    evmap(Arrays.asList("section", section)));
        }
        int n = QualityGate.countChineseChars(body);
        int min = asInt(rule.get("min"), 0);
        int max = asInt(rule.get("max"), Integer.MAX_VALUE);
        Map<String, Object> ev = evmap(Arrays.asList("fired", true, "section", section,
                "wordCount", n, "min", min, "max", max));
        if (n < min || n > max) {
            ev.put("passed", false);
            ev.put("result", "字数 " + n + "，区间 [" + min + "," + max + "] ✗");
            return FieldRuleExecutor.RuleEval.fail(failMsg + "（实际 " + n + " 字）", ev);
        }
        ev.put("passed", true);
        ev.put("result", "字数 " + n + "，区间 [" + min + "," + max + "] ✓");
        return FieldRuleExecutor.RuleEval.ok(ev);
    }

    /**
     * key_points：段正文覆盖 required_key_points 每个要点（括号前主词包含匹配）。 
     *
     * @param rule 规则。
     * @param bodies 请求体。
     * @param failMsg 失败消息。
     * @return 返回处理结果。
     */
    private static FieldRuleExecutor.RuleEval checkKeyPoints(Map<String, Object> rule,
                                                           Map<String, String> bodies, String failMsg) {
        String section = String.valueOf(rule.getOrDefault("section", ""));
        String body = bodies.get(section);
        if (body == null || body.isBlank()) {
            return FieldRuleExecutor.RuleEval.skipped("empty_field", "段正文缺失（§" + section + "）",
                    evmap(Arrays.asList("section", section)));
        }
        Object pts = rule.get("key_points");
        if (!(pts instanceof List<?> list) || list.isEmpty()) {
            return FieldRuleExecutor.RuleEval.skipped("no_op", "规则未声明 key_points 要点",
                    evmap(Arrays.asList("section", section)));
        }
        List<String> covered = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (Object p : list) {
            String point = String.valueOf(p);
            String key = matchKey(point);
            if (!key.isEmpty() && body.contains(key)) {
                covered.add(point);
            } else {
                missing.add(point);
            }
        }
        Map<String, Object> ev = evmap(Arrays.asList("fired", true, "section", section,
                "covered", covered, "missing", missing, "total", list.size()));
        if (!missing.isEmpty()) {
            ev.put("passed", false);
            ev.put("result", "要点覆盖 " + covered.size() + "/" + list.size()
                    + "，缺失: " + String.join("、", missing) + " ✗");
            return FieldRuleExecutor.RuleEval.fail(failMsg + "（缺失: " + String.join("、", missing) + "）", ev);
        }
        ev.put("passed", true);
        ev.put("result", "要点覆盖 " + covered.size() + "/" + list.size() + " ✓");
        return FieldRuleExecutor.RuleEval.ok(ev);
    }

    /**
     * source_annotation：data_rule=must_annotate_source → 段正文含（来源：…）等标注。 
     *
     * @param rule 规则。
     * @param bodies 请求体。
     * @param failMsg 失败消息。
     * @return 返回处理结果。
     */
    private static FieldRuleExecutor.RuleEval checkSourceAnnotation(Map<String, Object> rule,
                                                                  Map<String, String> bodies, String failMsg) {
        String section = String.valueOf(rule.getOrDefault("section", ""));
        String body = bodies.get(section);
        if (body == null || body.isBlank()) {
            return FieldRuleExecutor.RuleEval.skipped("empty_field", "段正文缺失（§" + section + "）",
                    evmap(Arrays.asList("section", section)));
        }
        int count = (int) QualityGate.SOURCE_PATTERN.matcher(body).results().count();
        Map<String, Object> ev = evmap(Arrays.asList("fired", true, "section", section, "annotationCount", count));
        if (count < 1) {
            ev.put("passed", false);
            ev.put("result", "来源标注 0 处 ✗");
            return FieldRuleExecutor.RuleEval.fail(failMsg + "（0 处来源标注）", ev);
        }
        ev.put("passed", true);
        ev.put("result", "来源标注 " + count + " 处 ✓");
        return FieldRuleExecutor.RuleEval.ok(ev);
    }

    // ── 章级规则 ──

    /**
     * min_total_words：全章中文字数 ≥ min（schema min_total_words）。 
     *
     * @param rule 规则。
     * @param content 内容。
     * @param failMsg 失败消息。
     * @return 返回处理结果。
     */
    private static FieldRuleExecutor.RuleEval checkMinTotalWords(Map<String, Object> rule,
                                                               String content, String failMsg) {
        int n = QualityGate.countChineseChars(content);
        int min = asInt(rule.get("min"), 0);
        Map<String, Object> ev = evmap(Arrays.asList("fired", true, "wordCount", n, "min", min));
        if (n < min) {
            ev.put("passed", false);
            ev.put("result", "全章字数 " + n + "，不足 " + min + " ✗");
            return FieldRuleExecutor.RuleEval.fail(failMsg + "（实际 " + n + " 字）", ev);
        }
        ev.put("passed", true);
        ev.put("result", "全章字数 " + n + " ≥ " + min + " ✓");
        return FieldRuleExecutor.RuleEval.ok(ev);
    }

    /**
     * citation_density：来源标注密度 ≥ min_density 条/千字（与 QualityGate 质检口径同源）。 
     *
     * @param rule 规则。
     * @param content 内容。
     * @param failMsg 失败消息。
     * @return 返回处理结果。
     */
    private static FieldRuleExecutor.RuleEval checkCitationDensity(Map<String, Object> rule,
                                                                 String content, String failMsg) {
        int wordCount = QualityGate.countChineseChars(content);
        if (wordCount == 0) {
            return FieldRuleExecutor.RuleEval.skipped("empty_field", "章正文无中文字数可评估", null);
        }
        int sourceCount = (int) QualityGate.SOURCE_PATTERN.matcher(content).results().count();
        double density = (double) sourceCount * 1000.0 / (double) wordCount;
        double minDensity = asDouble(rule.get("min_density"), 0.0);
        Map<String, Object> ev = evmap(Arrays.asList("fired", true, "sourceCount", sourceCount,
                "wordCount", wordCount, "density", density, "threshold", minDensity));
        if (density < minDensity) {
            ev.put("passed", false);
            ev.put("result", "引用密度 " + String.format(Locale.ROOT, "%.1f", density) + " 条/千字（阈值 "
                    + minDensity + "）✗");
            return FieldRuleExecutor.RuleEval.fail(failMsg + "（阈值 " + minDensity
                    + " 条/千字，实际 " + String.format(Locale.ROOT, "%.1f", density) + "）", ev);
        }
        ev.put("passed", true);
        ev.put("result", "引用密度 " + String.format(Locale.ROOT, "%.1f", density) + " 条/千字（"
                + sourceCount + " 条来源 / " + wordCount + " 字）✓");
        return FieldRuleExecutor.RuleEval.ok(ev);
    }

    /**
     * forbidden：全章正文不出现 global_forbidden 任一禁语（命中即失败，逐项列明）。 
     *
     * @param rule 规则。
     * @param content 内容。
     * @param failMsg 失败消息。
     * @return 返回处理结果。
     */
    private static FieldRuleExecutor.RuleEval checkForbidden(Map<String, Object> rule,
                                                           String content, String failMsg) {
        Object terms = rule.get("forbidden");
        if (!(terms instanceof List<?> list) || list.isEmpty()) {
            return FieldRuleExecutor.RuleEval.skipped("no_op", "规则未声明 forbidden 禁语清单", null);
        }
        List<String> hits = new ArrayList<>();
        for (Object t : list) {
            String term = String.valueOf(t);
            if (!term.isBlank() && content.contains(term)) {
                hits.add(term);
            }
        }
        Map<String, Object> ev = evmap(Arrays.asList("fired", true, "hits", hits, "scanned", list.size()));
        if (!hits.isEmpty()) {
            ev.put("passed", false);
            ev.put("result", "命中禁语: " + String.join("、", hits) + " ✗");
            return FieldRuleExecutor.RuleEval.fail(failMsg + "（命中: " + String.join("、", hits) + "）", ev);
        }
        ev.put("passed", true);
        ev.put("result", "禁语扫描 " + list.size() + " 项，无命中 ✓");
        return FieldRuleExecutor.RuleEval.ok(ev);
    }

    // ── 工具 ──

    /**
     * 章 id：优先规则显式 chapter（如 "ch5"），缺省按 "ch"+field 推导（DD 结构约定）。 
     *
     * @param rule 规则。
     * @return 返回处理结果。
     */
    private static String chapterIdOf(Map<String, Object> rule) {
        Object ch = rule.get("chapter");
        if (ch != null && !String.valueOf(ch).isBlank()) {
            return String.valueOf(ch);
        }
        Object field = rule.get("field");
        return "ch" + (field == null ? "" : String.valueOf(field));
    }

    /**
     * 要点匹配主词：取首个括号（中英）前的部分（如「分类结果（优质类/…）」→「分类结果」）。 
     *
     * @param point 点。
     * @return 返回匹配键的结果。
     */
    private static String matchKey(String point) {
        String p = point.trim();
        int cut = p.indexOf('（');
        if (cut < 0) {
            cut = p.indexOf('(');
        }
        return cut <= 0 ? p : p.substring(0, cut).trim();
    }

    /**
     * 数值参数兼容两形态（schema word_range 为字符串数组，合成后仍可能是 "200"）。 
     *
     * @param v 参数 v。
     * @param def 定义。
     * @return 返回处理结果。
     */
    private static int asInt(Object v, int def) {
        if (v instanceof Number num) {
            return num.intValue();
        }
        try {
            return v == null ? def : Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static double asDouble(Object v, double def) {
        if (v instanceof Number num) {
            return num.doubleValue();
        }
        try {
            return v == null ? def : Double.parseDouble(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /**
     * 证据构造器（kv 交替，同 FieldRuleExecutor.evmap 模式）。 
     *
     * @param kv 键值。
     * @return 返回处理结果。
     */
    private static Map<String, Object> evmap(List<Object> kv) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.size(); i += 2) {
            m.put(String.valueOf(kv.get(i)), kv.get(i + 1));
        }
        return m;
    }
}

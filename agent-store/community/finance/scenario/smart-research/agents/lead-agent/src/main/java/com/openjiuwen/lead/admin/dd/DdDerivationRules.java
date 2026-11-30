/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.dd;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * DD（尽调）推导规则声明/合成统一入口 —— 推导图 rules 平移 MinIO 声明化（2026-09-18）。
 * 
 * <p>背景：DD 8 个 skill.schema.yaml 原只声明质量字段（无内联 rules），控制器对 DD 分支
 * 内存合成 sections[].rules[] 供 analyzer 出链（方案B）。平移后 8 zip 已内联声明，本类把
 * 合成逻辑从 {@code ExplainabilityController} 收敛到此，「平台层零合成」判据
 * （场景复制范式 §4.2）落地：已声明的 schema 直接消费声明，合成退为未迁移 schema 的兜底。</p>
 * 
 * <p>消费方式：{@code if (isDd) DdDerivationRules.prepareSchemas(schemas);} ——
 * <b>每 schema 独立判定</b>（粒度=单 schema：任一 section 声明 rules 即整 schema 视为已声明，
 * 防混合态下章级三件套挂靠首段漂移），支持分批平移不断链。</p>
 * 
 * <p>v3.1 补齐三项（章节 skill 编写范式 §11）：
 * <ul>
 *   <li>#9 severity 合法化：合成规则 severity 由非法值 "ADVISORY" 改 {@link #SYNTHESIZED_SEVERITY}
 *       （"hint"）——ADVISORY 经 Severity.parse 静默回落 FATAL 假红，hint=提示级与「写作引导约束
 *       非硬门」语义一致且前端琥珀账目渲染不变（仅 FATAL 渲染红）；min_total_words 仍不标
 *       severity（默认 FATAL 硬门，与质检页签同口径）。</li>
 *   <li>#2 整章兜底键：{@link #resolveFallbackSection} 从 schema 顶层 fallback_section 读
 *       （首个非空胜，fail-open 回落调用方默认 "1"），替代控制器硬编码分支。</li>
 *   <li>#6 light_check：消费端在 EddQualityRule（schema 顶层 light_check: true 豁免质检 rules，
 *       本类不涉及）。</li>
 * </ul></p>
 *
 * @since v1.0.0
 */
public final class DdDerivationRules {
    /**
     * 合成规则 severity（非章级字数硬门一律提示级）：合法词表=fatal/warning/hint
     * （Severity.parse 同源）；"hint" 下前端琥珀账目渲染与旧 ADVISORY 意图一致。
     */
    public static final String SYNTHESIZED_SEVERITY = "hint";
    // ════════════════════════════════════════════════════════════════
    //  账3（2026-09-19）：结论章/栏位/标签 schema 派生 + 章间依赖映射
    //  depends_on_chapters 的推导图消费点（此前仅编排侧 AgentBuilderService 读它）
    // ════════════════════════════════════════════════════════════════

    /** 结论栏位次位键：DdSectionBodyParser 整章兜底块（结构键，非内容硬编码）。 */
    private static final String CONCLUSION_FALLBACK_FIELD = "1";

    private DdDerivationRules() {}

    /**
     * DD schema 规则准备（声明优先）：已内联 rules 的 schema 原样保留（analyzer 直接消费），
     * 未迁移的按质量字段内存合成兜底。幂等（合成只写无 rules 的 schema）。
     *
     * @param schemas 结构列表。
     */
    public static void prepareSchemas(Map<String, Map<String, Object>> schemas) {
        if (schemas == null || schemas.isEmpty()) {
            return;
        }
        for (Map<String, Object> schema : schemas.values()) {
            if (!hasDeclaredRules(schema)) {
                synthesizeRules(schema);
            }
        }
    }

    /**
     * schema 是否已内联声明 rules —— 任一 section 声明非空 rules 即整 schema 视为已声明。
     * 粒度取整 schema 而非单 section：章级三件套（min_total_words/citation_density/forbidden）
     * 语义上挂「首段」，单 section 粒度会造成混合态下挂靠位置漂移。
     *
     * @param schema 结构。
     * @return 返回布尔结果。
     */
    public static boolean hasDeclaredRules(Map<String, Object> schema) {
        if (schema == null) {
            return false;
        }
        Object sectionsObj = schema.get("sections");
        if (!(sectionsObj instanceof Map<?, ?> sm)) {
            return false;
        }
        for (Object defObj : sm.values()) {
            if (defObj instanceof Map<?, ?> secDef && secDef.get("rules") instanceof List<?> rules
                    && !rules.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 整章兜底键（DerivationSpec.sectionBodyFallbackKey，账1 并账 §11#2）：从 schemas 顶层
     * fallback_section 读，首个非空胜；全部未声明回落调用方默认（EDD/存量 DD="1"，零 diff）。
     *
     * @param schemas 结构列表。
     * @param def 定义。
     * @return 返回解析回退章节的结果。
     */
    public static String resolveFallbackSection(Map<String, Map<String, Object>> schemas, String def) {
        if (schemas != null) {
            for (Map<String, Object> schema : schemas.values()) {
                if (schema == null) {
                    continue;
                }
                Object v = schema.get("fallback_section");
                if (v != null && !String.valueOf(v).isBlank()) {
                    return String.valueOf(v).trim();
                }
            }
        }
        return def;
    }
    /**
     * DD 结论拓扑派生结果：chapterId=null=声明不全（fail-open，调用方回现状字面量）；
     * dependsOnByChapterId 独立成立（章间依赖不依赖结论要素齐全）。
     *
     * @param chapterId              结论章 id（首个声明非空 depends_on_chapters 的 DD 章，8 章包=ch5）
     * @param conclusionFields       结论取值栏位=[judgment 段 sid, 兜底块 "1"]
     * @param conclusionLabel        结论标签=schema chapter_name（如「第五章 综合信用风险分析」）
     * @param conclusionDetailLabel  结论详注=段号+段题+（综合判断）
     * @param dependsOnByChapterId   章间依赖映射 chapterId→依赖章 id 列表（skill 名解析，不可解析剔除）
     */
    public record DdConclusionTopology(String chapterId, List<String> conclusionFields,
                                        String conclusionLabel, String conclusionDetailLabel,
                                        Map<String, List<String>> dependsOnByChapterId) {}

    /**
     * 从 def sections 顺序 + schema 声明派生 DD 结论拓扑（账3：兼容 5 章/8 章 def，替代
     * 控制器 ch5/§5.4/章名硬编码）。派生不看章数、只看声明：首个非空 depends_on_chapters
     * 的 DD 章=汇总章（8 章包与 5 章包都落 ch5=credit-risk，与三轮拍板形态一致）。
     * 声明不全（无 chapter_name / 无 judgment 段）→ {@code chapterId=null}，调用方 fail-open；
     * 依赖映射不受影响照常下发。章号位次与 analyzer 同口径（非场景章也占位，错位则全图偏移）。
     *
     * @param orderedSkillNames 有序技能名称列表。
     * @param ddSkillPrefix 参数 ddSkillPrefix。
     * @param chapterIdPrefix 章节ID前缀。
     * @param schemas 结构列表。
     * @return 返回处理结果。
     */
    public static DdConclusionTopology resolveConclusionTopology(List<String> orderedSkillNames,
            String ddSkillPrefix, String chapterIdPrefix, Map<String, Map<String, Object>> schemas) {
        Map<String, List<String>> depsByChapter = new LinkedHashMap<>();
        Map<String, String> skillToChapter = new LinkedHashMap<>();
        String aggChapter = null;
        Map<String, Object> aggSchema = null;
        if (orderedSkillNames != null) {
            int chIdx = 0;
            for (String name : orderedSkillNames) {
                chIdx++;
                if (name == null || !name.startsWith(ddSkillPrefix)) {
                    continue;
                }
                String chapterId = chapterIdPrefix + chIdx;
                skillToChapter.put(name, chapterId);
                Map<String, Object> schema = schemas == null ? null : schemas.get(name);
                if (schema == null) {
                    continue;
                }
                List<String> deps = strList(schema.get("depends_on_chapters"));
                if (deps.isEmpty()) {
                    continue;
                }
                depsByChapter.put(chapterId, deps);
                if (aggChapter == null) {
                    aggChapter = chapterId;
                    aggSchema = schema;
                }
            }
        }
        // 依赖映射：skill 名 → chapterId（保序去重；sections 外的依赖=外挂章，剔除不产坏边）
        Map<String, List<String>> depEdges = buildDependencyEdges(depsByChapter, skillToChapter);
        // 结论派生（全要素齐才出，缺任一回 null=现状字面量，零 diff 保护）
        ConclusionSpec conclusion = deriveConclusion(aggChapter, aggSchema);
        return new DdConclusionTopology(conclusion.chapterId(), conclusion.fields(), conclusion.label(),
            conclusion.detail(), depEdges);
    }

    /**
     * 结论派生结果（全要素不齐时为 null/空集）。
     *
     * @param chapterId 汇总章ID。
     * @param fields 结论字段。
     * @param label 结论标签。
     * @param detail 结论明细。
     */
    private record ConclusionSpec(String chapterId, List<String> fields, String label, String detail) {}

    /**
     * 依赖映射：skill 名 → chapterId（保序去重；sections 外的依赖=外挂章，剔除不产坏边）。
     *
     * @param depsByChapter 各章声明的依赖 skill 名。
     * @param skillToChapter skill 名到章ID的映射。
     * @return 章ID到章ID的依赖边。
     */
    private static Map<String, List<String>> buildDependencyEdges(Map<String, List<String>> depsByChapter,
            Map<String, String> skillToChapter) {
        Map<String, List<String>> depEdges = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : depsByChapter.entrySet()) {
            Set<String> mapped = new LinkedHashSet<>();
            for (String dep : e.getValue()) {
                String depCh = skillToChapter.get(dep);
                if (depCh != null) {
                    mapped.add(depCh);
                }
            }
            depEdges.put(e.getKey(), List.copyOf(mapped));
        }
        return depEdges;
    }

    /**
     * 结论派生（全要素齐才出，缺任一回 null=现状字面量，零 diff 保护）。
     *
     * @param aggChapter 汇总章ID。
     * @param aggSchema 汇总章 schema。
     * @return 结论派生结果。
     */
    private static ConclusionSpec deriveConclusion(String aggChapter, Map<String, Object> aggSchema) {
        if (aggSchema == null) {
            return new ConclusionSpec(null, List.of(), null, null);
        }
        Object cnObj = aggSchema.get("chapter_name");
        String labelRaw = cnObj == null ? "" : String.valueOf(cnObj).trim();
        String[] synth = findJudgmentSection(aggSchema);
        if (labelRaw.isBlank() || synth.length == 0) {
            return new ConclusionSpec(null, List.of(), null, null);
        }
        return new ConclusionSpec(aggChapter, List.of(synth[0], CONCLUSION_FALLBACK_FIELD), labelRaw,
            synth[0] + " " + synth[1] + "（综合判断）");
    }

    /**
     * schema sections 中首个 judgment.enabled=true 的段 [sid, title]（结论综合栏位，如 §5.4 客户分类）。 
     *
     * @param schema 结构。
     * @return 返回处理结果。
     */
    private static String[] findJudgmentSection(Map<String, Object> schema) {
        Object sectionsObj = schema.get("sections");
        if (!(sectionsObj instanceof Map<?, ?> sm)) {
            return new String[0];
        }
        List<String> keys = new ArrayList<>();
        for (Object k : sm.keySet()) {
            keys.add(String.valueOf(k));
        }
        keys.sort(String.CASE_INSENSITIVE_ORDER);
        for (String sid : keys) {
            Object defObj = sm.get(sid);
            if (!(defObj instanceof Map<?, ?> secRaw)) {
                continue;
            }
            Object jm = secRaw.get("judgment");
            if (jm instanceof Map<?, ?> j && Boolean.TRUE.equals(j.get("enabled"))) {
                Object title = secRaw.get("title");
                return new String[]{sid, title == null ? "" : String.valueOf(title).trim()};
            }
        }
        return new String[0];
    }

    /**
     * DD 规则内存合成（兜底路径，原 ExplainabilityController.synthesizeDdRules 平移）：
     * DD skill schema 只声明质量字段（无内联 rules）时，按声明合成 sections[].rules[] 供
     * analyzer 逐条评估出链。映射：word_range→word_count、required_key_points→key_points、
     * data_rule=must_annotate_source→source_annotation（段级）；min_total_words→min_total_words、
     * ref_density_min→citation_density、global_forbidden→forbidden（章级，挂首段）。
     * 规则 field=章号 → 输入节点读该章检索来源（DdSourceFieldsFetcher 同键）；
     * this_field 预置章号，analyzer putIfAbsent 不再补段号。
     *
     * @param schema 结构。
     */
    @SuppressWarnings("unchecked")
    public static void synthesizeRules(Map<String, Object> schema) {
        if (schema == null) {
            return;
        }
        Object sectionsObj = schema.get("sections");
        if (!(sectionsObj instanceof Map<?, ?> smRaw) || ((Map<?, ?>) smRaw).isEmpty()) {
            return;
        }
        Map<String, Object> sm = (Map<String, Object>) smRaw;
        List<String> keys = new ArrayList<>(sm.keySet());
        keys.sort(String.CASE_INSENSITIVE_ORDER);
        int minTotalWords = intOf(schema.get("min_total_words"), 0);
        double refDensityMin = doubleOf(schema.get("ref_density_min"), 0.0);
        List<String> forbidden = strList(schema.get("global_forbidden"));
        boolean isChapterRulesAttached = false;
        for (String sid : keys) {
            int chapterNo = leadingInt(sid);
            if (chapterNo <= 0) {
                continue;
            }
            Object defObj = sm.get(sid);
            if (!(defObj instanceof Map<?, ?> secRaw)) {
                continue;
            }
            Map<String, Object> secDef = (Map<String, Object>) secRaw;
            String chNo = String.valueOf(chapterNo);
            List<Map<String, Object>> rules = new ArrayList<>(sectionRules(sid, secDef, chNo));
            // 章级：挂首段（analyzer 按段遍历成链，规则无 section → 评估读整章正文）
            if (!isChapterRulesAttached) {
                isChapterRulesAttached = true;
                rules.addAll(chapterRules(chNo, minTotalWords, refDensityMin, forbidden));
            }
            markSynthesizedSeverity(rules);
            if (!rules.isEmpty()) {
                secDef.put("rules", rules);
            }
        }
    }

    /**
     * 段级规则：word_range → word_count、required_key_points → key_points、must_annotate_source → source_annotation。
     *
     * @param sid 段号。
     * @param secDef 段定义。
     * @param chNo 章号。
     * @return 段级规则列表。
     */
    private static List<Map<String, Object>> sectionRules(String sid, Map<String, Object> secDef, String chNo) {
        List<Map<String, Object>> rules = new ArrayList<>();
        // 段级：word_range（schema 为字符串数组，intOf/doubleOf 兼容两形态）
        List<String> wr = strList(secDef.get("word_range"));
        if (wr.size() >= 2) {
            rules.add(ddRule("word_count", chNo, sid, Arrays.asList("min", wr.get(0), "max", wr.get(1),
                "fail_msg", "段字数不在 [" + wr.get(0) + "," + wr.get(1) + "] 区间")));
        }
        List<String> keyPoints = strList(secDef.get("required_key_points"));
        if (!keyPoints.isEmpty()) {
            rules.add(ddRule("key_points", chNo, sid, Arrays.asList("key_points", keyPoints,
                "fail_msg", "要点未全覆盖")));
        }
        if ("must_annotate_source".equals(String.valueOf(secDef.get("data_rule")))) {
            rules.add(ddRule("source_annotation", chNo, sid,
                Arrays.asList("fail_msg", "段落缺少来源标注（（来源：…）/（数据来源：…）/[来源：…]）")));
        }
        return rules;
    }

    /**
     * 章级规则：min_total_words / citation_density / forbidden（仅挂首段）。
     *
     * @param chNo 章号。
     * @param minTotalWords 全章最小字数（0 表示不限）。
     * @param refDensityMin 引用密度下限（0 表示不限）。
     * @param forbidden 禁语清单。
     * @return 章级规则列表。
     */
    private static List<Map<String, Object>> chapterRules(String chNo, int minTotalWords, double refDensityMin,
            List<String> forbidden) {
        List<Map<String, Object>> rules = new ArrayList<>();
        if (minTotalWords > 0) {
            rules.add(ddRule("min_total_words", chNo, null, Arrays.asList("min", minTotalWords,
                "fail_msg", "全章字数不足 " + minTotalWords)));
        }
        if (refDensityMin > 0) {
            rules.add(ddRule("citation_density", chNo, null, Arrays.asList("min_density", refDensityMin,
                "fail_msg", "引用密度不达标")));
        }
        if (!forbidden.isEmpty()) {
            rules.add(ddRule("forbidden", chNo, null, Arrays.asList("forbidden", forbidden,
                "fail_msg", "正文出现禁语")));
        }
        return rules;
    }

    /**
     * 严重度口径：运行时质检门只强制章级字数（min_total_words，与质检页签同口径）=硬门；其余标提示级。
     *
     * <p>段级字数区间/要点覆盖/来源标注 + 引用密度 + 禁语是 skill schema 的**写作引导约束**（质检不强制，
     * 未达 ≠ 报告不合格），标提示级供前端归入折叠区琥珀账目，不渲染红色失败链、不计入结论卡
     * 「N 条未通过」。v3.1 §11#9：旧值 "ADVISORY" 非 Severity 合法枚举（parse 静默回落 FATAL 假红），改 "hint"。
     *
     * @param rules 规则列表（原地写 severity）。
     */
    private static void markSynthesizedSeverity(List<Map<String, Object>> rules) {
        for (Map<String, Object> r : rules) {
            if (!"min_total_words".equals(r.get("type"))) {
                r.put("severity", SYNTHESIZED_SEVERITY);
            }
        }
    }

    /**
     * DD 合成规则构造：field/this_field=章号（输入节点读检索来源），section=段号（章级规则 null）。 
     *
     * @param type 类型。
     * @param chapterNo 章节编号。
     * @param section 章节。
     * @param kv 键值。
     * @return 返回处理结果。
     */
    private static Map<String, Object> ddRule(String type, String chapterNo, String section, List<Object> kv) {
        Map<String, Object> r = new java.util.LinkedHashMap<>();
        r.put("type", type);
        r.put("field", chapterNo);
        r.put("this_field", chapterNo);
        if (section != null) {
            r.put("section", section);
        }
        for (int i = 0; i + 1 < kv.size(); i += 2) {
            r.put(String.valueOf(kv.get(i)), kv.get(i + 1));
        }
        return r;
    }

    /**
     * 段号前导整数（"5.1"→5；无前导数字→-1 跳过）。 
     *
     * @param s 参数 s。
     * @return 返回处理结果。
     */
    static int leadingInt(String s) {
        if (s == null) {
            return -1;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\d+").matcher(s.trim());
        return m.find() ? Integer.parseInt(m.group()) : -1;
    }

    /**
     * 对象→非空字符串列表（null/非列表/空白项剔除）。 
     *
     * @param v 参数 v。
     * @return 返回处理结果。
     */
    static List<String> strList(Object v) {
        if (!(v instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            if (o != null && !String.valueOf(o).isBlank()) {
                out.add(String.valueOf(o));
            }
        }
        return out;
    }

    /**
     * 对象→int（Number/可解析字符串；否则默认值）。 
     *
     * @param v 参数 v。
     * @param def 定义。
     * @return 返回处理结果。
     */
    static int intOf(Object v, int def) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null ? def : Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /**
     * 对象→double（Number/可解析字符串；否则默认值）。 
     *
     * @param v 参数 v。
     * @param def 定义。
     * @return 返回处理结果。
     */
    static double doubleOf(Object v, double def) {
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return v == null ? def : Double.parseDouble(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.dd;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 账1（推导图 rules 平移 MinIO 声明化）等价锁 —— 8 对 before/after fixture：
 * before=线上 schema（无内联 rules，sha 对齐 2026-09-18 下载件），after=外科脚本产物
 * （纯插入 rules 块 + fallback_section，dd_rules_migrate.py --gen 生成）。
 *
 * <p>核心断言：DdDerivationRules 内存合成（兜底路径）产出的 sections[].rules 与
 * schema 内联声明<b>逐条等价</b>——声明化后推导图链路零 diff。另锁 v3.1 并账：
 * §11#9 severity 合法值（hint，无 ADVISORY）、§11#2 fallback_section 声明读取。</p>
 */
class DdDerivationRulesTest {
    private static final List<String> SKILLS = List.of(
        "due-diligence-credit-risk",
        "due-diligence-financial-needs",
        "due-diligence-financial-solution",
        "due-diligence-followup-points",
        "due-diligence-industry-profile",
        "due-diligence-region-profile",
        "due-diligence-sentiment-profile",
        "due-diligence-shareholder-profile");
    // ════════════════════════════════════════════════════════════════
    //  账3：结论章/栏位/标签 schema 派生 + 章间依赖映射（depends_on_chapters 消费点）
    // ════════════════════════════════════════════════════════════════

    /** 8 章 def 的 sections 顺序（live 主线 def 同构）：ch1-4 素材 → ch5 汇总 → ch6-8 递进。 */
    private static final List<String> DEF_ORDER_8 = List.of(
        "due-diligence-industry-profile",       // ch1
        "due-diligence-shareholder-profile",    // ch2
        "due-diligence-sentiment-profile",      // ch3
        "due-diligence-region-profile",         // ch4
        "due-diligence-credit-risk",            // ch5 汇总
        "due-diligence-financial-needs",        // ch6
        "due-diligence-financial-solution",     // ch7
        "due-diligence-followup-points");       // ch8

    @SuppressWarnings("unchecked")
    private static Map<String, Object> load(String name, String suffix) throws Exception {
        try (InputStream in = DdDerivationRulesTest.class
                .getResourceAsStream("/ddrules/" + name + "." + suffix + ".yaml")) {
            assertNotNull(in, "fixture 缺失: " + name + "." + suffix);
            return new Yaml().load(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static Map<String, Map<String, Object>> wrap(Map<String, Object> schema) {
        Map<String, Map<String, Object>> m = new LinkedHashMap<>();
        m.put("due-diligence-x", schema);
        return m;
    }

    /**
     * 核心等价：声明(.after) == 合成(before 过 prepareSchemas)。Map.equals 对 List 敏感顺序、对 Map 键序不敏感。 
     *
     * @throws Exception 异常。
     */
    @Test
    void declaredRulesEqualToSynthesized_forAllEightSchemas() throws Exception {
        for (String name : SKILLS) {
            Map<String, Object> before = load(name, "before");
            DdDerivationRules.prepareSchemas(wrap(before));   // 兜底合成就地写 rules
            Map<String, Object> after = load(name, "after");
            Map<String, Object> afterSections = (Map<String, Object>) after.get("sections");
            assertEquals(afterSections, before.get("sections"),
                name + ": 声明 rules 与内存合成不等价");
            // fallback_section：声明文件顶层键 = resolveFallbackSection 读出值
            assertEquals(String.valueOf(after.get("fallback_section")),
                DdDerivationRules.resolveFallbackSection(wrap(after), "DEFAULT"),
                name + ": fallback_section 声明读取不符");
        }
    }

    /**
     * 声明优先：schema 任一 section 已声明 rules → 整 schema 跳过合成（不被兜底覆盖）。 
     */
    @Test
    void declaredSchemasAreNotResynthesized() {
        Map<String, Object> declared = new LinkedHashMap<>();
        declared.put("min_total_words", 1000);
        Map<String, Object> sec = new LinkedHashMap<>();
        sec.put("word_range", List.of("100", "200"));
        List<Map<String, Object>> pre = new ArrayList<>();
        Map<String, Object> custom = new LinkedHashMap<>();
        custom.put("type", "custom_marker_rule");
        custom.put("field", "1");
        pre.add(custom);
        sec.put("rules", pre);
        declared.put("sections", new LinkedHashMap<>(Map.of("1.1", sec)));

        DdDerivationRules.prepareSchemas(wrap(declared));

        Map<String, Object> secAfter = (Map<String, Object>)
            ((Map<String, Object>) declared.get("sections")).get("1.1");
        assertEquals(1, ((List<?>) secAfter.get("rules")).size(), "声明被兜底覆盖");
        assertEquals("custom_marker_rule",
            ((Map<?, ?>) ((List<?>) secAfter.get("rules")).get(0)).get("type"),
            "声明 rules 内容被改写");
        assertTrue(DdDerivationRules.hasDeclaredRules(declared));
    }

    /**
     * 未声明 schema 仍走兜底合成（混合态/未迁移 schema 不断链）。 
     */
    @Test
    void undeclaredSchemasStillSynthesize() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("min_total_words", 800);
        Map<String, Object> sec = new LinkedHashMap<>();
        sec.put("word_range", List.of("150", "300"));
        schema.put("sections", new LinkedHashMap<>(Map.of("2.1", sec)));

        assertFalse(DdDerivationRules.hasDeclaredRules(schema));
        DdDerivationRules.prepareSchemas(wrap(schema));
        Map<String, Object> secAfter = (Map<String, Object>)
            ((Map<String, Object>) schema.get("sections")).get("2.1");
        List<?> rules = (List<?>) secAfter.get("rules");
        assertNotNull(rules, "未声明 schema 未触发兜底合成");
        assertEquals("word_count", ((Map<?, ?>) rules.get(0)).get("type"));
    }

    /**
     * §11#2：fallback_section 首个非空胜；全未声明回落调用方默认。 
     */
    @Test
    void fallbackSection_firstNonBlankWins_elseDefault() {
        Map<String, Map<String, Object>> none = new LinkedHashMap<>();
        assertEquals("DEFAULT", DdDerivationRules.resolveFallbackSection(none, "DEFAULT"));
        assertEquals("DEFAULT", DdDerivationRules.resolveFallbackSection(null, "DEFAULT"));

        Map<String, Object> blank = new LinkedHashMap<>();
        blank.put("fallback_section", "  ");
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("fallback_section", "5");
        Map<String, Map<String, Object>> schemas = new LinkedHashMap<>();
        schemas.put("a", blank);
        schemas.put("b", first);
        assertEquals("5", DdDerivationRules.resolveFallbackSection(schemas, "DEFAULT"),
            "空白声明应跳过、首个非空胜");
    }

    /**
     * §11#9：两条路径（声明 after / 合成 before）severity 全合法、无 ADVISORY；min_total_words 保持无 severity（FATAL 硬门）。 
     *
     * @throws Exception 异常。
     */
    @Test
    void severityLegalOnBothPaths_noAdvisory() throws Exception {
        for (String name : SKILLS) {
            Map<String, Object> before = load(name, "before");
            DdDerivationRules.prepareSchemas(wrap(before));
            Map<String, Object> after = load(name, "after");
            for (Map<String, Object> schema : List.of(before, after)) {
                assertSeverityLegal(name, schema);
            }
            // 全链无 ADVISORY 残留（§11#9 根治对象）
            for (Map<String, Object> schema : List.of(before, after)) {
                Map<String, Object> sections = (Map<String, Object>) schema.get("sections");
                assertTrue(String.valueOf(sections).indexOf("ADVISORY") < 0,
                    name + " 残留非法值 ADVISORY");
            }
        }
    }

    /**
     * 校验单个 schema 的所有规则 severity 取值合法，且 min_total_words 不带 severity。
     *
     * @param name schema 名。
     * @param schema schema 内容。
     */
    @SuppressWarnings("unchecked")
    private static void assertSeverityLegal(String name, Map<String, Object> schema) {
        List<String> legal = List.of("fatal", "warning", "hint");
        Map<String, Object> sections = (Map<String, Object>) schema.get("sections");
        for (Map.Entry<String, Object> e : sections.entrySet()) {
            Object rulesObj = ((Map<?, ?>) e.getValue()).get("rules");
            if (!(rulesObj instanceof List<?> rules)) {
                continue;
            }
            for (Object r : rules) {
                Map<?, ?> rule = (Map<?, ?>) r;
                Object sev = rule.get("severity");
                if (sev != null) {
                    assertTrue(legal.contains(String.valueOf(sev).toLowerCase(Locale.ROOT)),
                        name + " " + e.getKey() + " 非法 severity: " + sev);
                }
                if ("min_total_words".equals(rule.get("type"))) {
                    assertNull(sev, name + " " + e.getKey() + " min_total_words 不应标 severity");
                }
            }
        }
    }

    /**
     * 规则总量对账：8 schema 声明 rules 总数=107（与 2026-09-17 演示实锤 meta.ruleEvaluated 一致）。 
     *
     * @throws Exception 异常。
     */
    @Test
    void totalDeclaredRulesEquals107() throws Exception {
        int total = 0;
        for (String name : SKILLS) {
            Map<String, Object> after = load(name, "after");
            Map<String, Object> sections = (Map<String, Object>) after.get("sections");
            for (Object defObj : sections.values()) {
                Object rules = ((Map<?, ?>) defObj).get("rules");
                if (rules instanceof List<?> list) {
                    total += list.size();
                }
            }
        }
        assertEquals(107, total);
    }
    private static Map<String, Map<String, Object>> loadAll() throws Exception {
        Map<String, Map<String, Object>> schemas = new LinkedHashMap<>();
        for (String name : SKILLS) {
            schemas.put(name, load(name, "after"));
        }
        return schemas;
    }

    /**
     * 核心派生：8 章包 → 结论章=ch5（首个声明 depends_on 的 DD 章），标签/栏位/详注与现状字面量逐字相等（零 diff 实证）。 
     *
     * @throws Exception 异常。
     */
    @Test
    void conclusionTopology_eightChapterDef_matchesCurrentLiterals() throws Exception {
        DdDerivationRules.DdConclusionTopology topo = DdDerivationRules.resolveConclusionTopology(
            DEF_ORDER_8, "due-diligence-", "ch", loadAll());
        assertEquals("ch5", topo.chapterId(), "结论章=首个声明 depends_on 的 DD 章");
        assertEquals(List.of("5.4", "1"), topo.conclusionFields(), "结论栏位=[judgment 段, 兜底块]");
        assertEquals("第五章 综合信用风险分析", topo.conclusionLabel(), "标签=schema chapter_name");
        assertEquals("5.4 客户分类（综合判断）", topo.conclusionDetailLabel(), "详注=段号+段题+（综合判断）");
    }

    /**
     * 章间依赖映射：skill 名 → chapterId，不可解析依赖剔除、保序；ch5=[ch1-4]，ch6-8 递进全量。 
     *
     * @throws Exception 异常。
     */
    @Test
    void conclusionTopology_dependsOnMappedToChapterIds() throws Exception {
        DdDerivationRules.DdConclusionTopology topo = DdDerivationRules.resolveConclusionTopology(
            DEF_ORDER_8, "due-diligence-", "ch", loadAll());
        Map<String, List<String>> deps = topo.dependsOnByChapterId();
        assertEquals(List.of("ch1", "ch2", "ch3", "ch4"), deps.get("ch5"));
        assertEquals(5, deps.get("ch6").size(), "ch6 递进含 ch5");
        assertEquals("ch5", deps.get("ch6").get(4), "ch6 依赖末位=ch5");
        assertEquals(6, deps.get("ch7").size(), "ch7 递进含 ch6");
        assertEquals("ch6", deps.get("ch7").get(5));
        assertEquals(7, deps.get("ch8").size(), "ch8 递进含 ch7");
        assertEquals("ch7", deps.get("ch8").get(6));
        assertFalse(deps.containsKey("ch1") || deps.containsKey("ch2")
            || deps.containsKey("ch3") || deps.containsKey("ch4"), "素材章无依赖声明不产边");
    }

    /**
     * 5 章 def：同样动态落 ch5——派生不看章数、只看声明（账3 验收「5 章 def 结论卡动态落」）。 
     *
     * @throws Exception 异常。
     */
    @Test
    void conclusionTopology_fiveChapterDef_landsDynamically() throws Exception {
        List<String> five = DEF_ORDER_8.subList(0, 5);
        DdDerivationRules.DdConclusionTopology topo = DdDerivationRules.resolveConclusionTopology(
            five, "due-diligence-", "ch", loadAll());
        assertEquals("ch5", topo.chapterId());
        assertEquals("第五章 综合信用风险分析", topo.conclusionLabel());
        assertEquals(List.of("ch1", "ch2", "ch3", "ch4"), topo.dependsOnByChapterId().get("ch5"));
    }

    /**
     * 无任何 depends_on 声明 → chapterId=null（fail-open 回现状字面量），依赖映射空。 
     */
    @Test
    void conclusionTopology_noDeclaration_fallsOpen() {
        DdDerivationRules.DdConclusionTopology topo = DdDerivationRules.resolveConclusionTopology(
            List.of("due-diligence-a", "due-diligence-b"), "due-diligence-", "ch", Map.of());
        assertNull(topo.chapterId(), "无声明应 fail-open（chapterId=null）");
        assertTrue(topo.dependsOnByChapterId().isEmpty());
    }

    /**
     * 依赖指向不在 sections 里的 skill（如外挂章）→ 该条剔除不产坏边。 
     *
     * @throws Exception 异常。
     */
    @Test
    void conclusionTopology_unknownDepSkillDropped() throws Exception {
        Map<String, Map<String, Object>> schemas = new LinkedHashMap<>();
        Map<String, Object> agg = load("due-diligence-credit-risk", "after");
        schemas.put("due-diligence-credit-risk", agg);
        // ordered 只给 credit-risk 自己：其依赖 ch1-4 的 skill 名解析不到 → 全剔除，但结论章仍=ch1（首个声明章）
        DdDerivationRules.DdConclusionTopology topo = DdDerivationRules.resolveConclusionTopology(
            List.of("due-diligence-credit-risk"), "due-diligence-", "ch", schemas);
        assertEquals("ch1", topo.chapterId(), "结论章按声明章在 sections 中的位次派生");
        assertTrue(topo.dependsOnByChapterId().get("ch1").isEmpty(), "不可解析依赖剔除");
    }
}

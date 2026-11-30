/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.qa;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A3 检查项目录端点契约（spec：质检透明化与免输入操作 2026-10-08；三层定名对齐 2026-10-09）。
 *
 * <p>{@code GET /api/qa-catalog?agentId=}——「我们查了啥」的后端单源下发：四层视图
 * （章级/报告级/语义通读+生成期旁路，每层 key/name/subtitle/items[{ruleType,name,desc,
 * category,categoryName}]，FRC 对外定名）+ 六分类图例（key/name）+ layerByRuleType 全量
 * 映射（legacy 钻取行归层反查）。前端目录 Modal 零硬编码（跨栈字面量契约铁律：层表/
 * 分类表/中文名只在 QaCatalog 一处）。agentId 必填归属校验（口径同 EventLogController）；
 * 目录为静态声明非会话数据，agentId 仅防无主查询。
 *
 * <p>路由锁用纯反射（lead 无 MockMvc 基建，惯例同 ApiPathContractTest）。
 */
class QaCatalogControllerTest {
    private static final java.util.Set<String> MECHANISMS = java.util.Set.of("deterministic", "llm_judge");

    @Test
    void routeContract_classLevelApiQaCatalog_methodLevelRootPath() throws Exception {
        Class<?> ctrl = Class.forName("com.openjiuwen.lead.admin.qa.QaCatalogController");
        RequestMapping rm = ctrl.getAnnotation(RequestMapping.class);
        assertNotNull(rm, "缺类级 @RequestMapping");
        assertArrayEquals(new String[]{"/api/qa-catalog"}, rm.value(), "类级路径契约被破坏");
        Method handler = null;
        for (Method m : ctrl.getDeclaredMethods()) {
            if (m.getName().equals("catalog")) {
                handler = m;
                break;
            }
        }
        assertNotNull(handler, "缺 catalog 方法");
        GetMapping gm = handler.getAnnotation(GetMapping.class);
        assertNotNull(gm, "catalog 缺 @GetMapping");
        assertArrayEquals(new String[]{}, gm.value(), "方法级=根路径（无路径段）");
    }

    /**
     * 目录形状（三层定名 2026-10-09）：四层全带 key/name/subtitle/items + 六分类图例 +
     * layerByRuleType 全量映射；层归属/条目字段抽验（防前端拿空壳）。 
     */
    @Test
    @SuppressWarnings("unchecked")
    void catalogThreeLayerSpotChecked() {
        QaCatalogController c = new QaCatalogController();
        Map<String, Object> out = c.catalog("demo_agent_001");
        assertEquals("demo_agent_001", out.get("agentId"));
        List<Map<String, Object>> layers = (List<Map<String, Object>>) out.get("layers");
        assertEquals(4, layers.size(), "四层（章级/报告级/语义通读/生成期）：" + layers);
        LayerScan scan = scanLayers(layers);
        assertEquals(36, scan.total(), "目录 36 项（两链+rail 真源，引用可溯性合并两态；Phase B T2 +通读审查）");
        assertEquals(7, scan.writeRail(), "生成期自动=rail 7 项");
        assertBucketCounts(scan.byLayer());
        assertLayerAttribution(scan.byLayer());
        assertCategories(out);
        assertLayerByRuleType((Map<String, String>) out.get("layerByRuleType"), scan.byLayer());
        assertMechanisms(out, scan.byLayer());
    }

    /**
     * 扫描四层下发结果：校验层/条目字段形状，并统计条目总数、rail 条目数与分层索引。
     *
     * @param layers 层列表。
     * @return 扫描结果。
     */
    @SuppressWarnings("unchecked")
    private static LayerScan scanLayers(List<Map<String, Object>> layers) {
        int total = 0;
        int writeRail = 0;
        Map<String, List<Map<String, Object>>> byLayer = new java.util.LinkedHashMap<>();
        for (Map<String, Object> layer : layers) {
            String key = requireText(layer.get("key"), "层 key 非字符串：" + layer);
            String name = requireText(layer.get("name"), "层定名：" + layer);
            String subtitle = requireText(layer.get("subtitle"), "层副标题：" + layer);
            List<Map<String, Object>> items = (List<Map<String, Object>>) layer.get("items");
            assertTrue(!key.isBlank(), "层 key：" + layer);
            assertTrue(!name.isBlank(), "层定名：" + layer);
            assertTrue(!subtitle.isBlank(), "层副标题：" + layer);
            for (Map<String, Object> it : items) {
                assertItemShape(it);
                if ("write_rail".equals(key)) {
                    writeRail++;
                }
                total++;
            }
            byLayer.put(key, items);
        }
        return new LayerScan(total, writeRail, byLayer);
    }

    /**
     * 校验单条目字段形状（ruleType/中文名/说明/六分类键/中文名）。
     *
     * @param it 条目。
     */
    private static void assertItemShape(Map<String, Object> it) {
        assertTrue(it.get("ruleType") instanceof String
                && !((String) it.get("ruleType")).isBlank(), "条目 ruleType：" + it);
        assertTrue(it.get("name") instanceof String, "条目中文名：" + it);
        assertTrue(it.get("desc") instanceof String, "条目说明：" + it);
        assertTrue(it.get("category") instanceof String, "条目六分类键：" + it);
        assertTrue(it.get("categoryName") instanceof String, "条目六分类中文名：" + it);
    }

    /**
     * 分桶计数校验（Phase A D1 挪层后口径 20/8/1+rail7）。
     *
     * @param byLayer 分层索引。
     */
    private static void assertBucketCounts(Map<String, List<Map<String, Object>>> byLayer) {
        assertEquals(20, byLayer.get("chapter_level").size(), "章级 20 项（36-rail7-报告8-语义1）");
        assertEquals(8, byLayer.get("report_level").size(), "报告级 8 项（D1 挪层：确定性 5+LLM 3）");
        assertEquals(1, byLayer.get("semantic_judge").size(), "语义通读 1 项（通读审查独撑）");
    }

    /**
     * 层归属抽验（与 QaCatalogTest 同源口径，端点侧防组装错位）。
     *
     * @param byLayer 分层索引。
     */
    private static void assertLayerAttribution(Map<String, List<Map<String, Object>>> byLayer) {
        assertTrue(byLayer.get("chapter_level").stream()
            .anyMatch(it -> "enum_check".equals(it.get("ruleType"))), "enum_check（栏位规则）归章级");
        assertTrue(byLayer.get("report_level").stream()
            .anyMatch(it -> "cross_chapter_number".equals(it.get("ruleType"))), "cross_chapter_number 归报告级");
        assertTrue(byLayer.get("report_level").stream()
            .anyMatch(it -> "global_consistency".equals(it.get("ruleType"))), "global_consistency 挪层归报告级（D1）");
        assertTrue(byLayer.get("semantic_judge").stream()
            .anyMatch(it -> "holistic_review".equals(it.get("ruleType"))), "通读审查独撑语义通读层");
    }

    /**
     * 六分类图例校验（key+name——Modal 不再按六分类分组，图例供批次小签/入口计数）。
     *
     * @param out 目录响应。
     */
    @SuppressWarnings("unchecked")
    private static void assertCategories(Map<String, Object> out) {
        List<Map<String, Object>> categories = (List<Map<String, Object>>) out.get("categories");
        assertEquals(6, categories.size(), "六分类图例：" + categories);
        for (Map<String, Object> cat : categories) {
            assertTrue(cat.get("key") instanceof String && cat.get("name") instanceof String,
                "图例 key/name：" + cat);
        }
    }

    /**
     * layerByRuleType 全量映射校验（面板 legacy 钻取行归层反查——含非目录复核类型）。
     *
     * @param layerByRuleType 规则类型到层的映射。
     * @param byLayer 分层索引。
     */
    private static void assertLayerByRuleType(Map<String, String> layerByRuleType,
            Map<String, List<Map<String, Object>>> byLayer) {
        assertEquals(42, layerByRuleType.size(),
            "全量映射=36 目录键+别名+防御性+两态合并键 source_unverifiable+非目录复核 3"
                + "（metric_loser_value/metric_period_unlabeled/citation_whitelist）");
        assertEquals("report_level", layerByRuleType.get("cross_chapter_number"));
        assertEquals("report_level", layerByRuleType.get("global_consistency"), "挪层四项之一（D1）");
        assertEquals("semantic_judge", layerByRuleType.get("holistic_review"), "通读审查独撑语义通读层");
        assertEquals("report_level", layerByRuleType.get("metric_loser_value"), "非目录复核类型在映射内");
        assertEquals("chapter_level", layerByRuleType.get("citation_whitelist"));
        for (List<Map<String, Object>> items : byLayer.values()) {
            for (Map<String, Object> it : items) {
                assertTrue(layerByRuleType.containsKey(it.get("ruleType")),
                    "目录键 " + it.get("ruleType") + " 应在 layerByRuleType");
            }
        }
    }

    /**
     * 机制小签数据面校验（D2）：条目 mechanism 字段 + mechanismByRuleType 索引 + 机制名/层叙事图例。
     *
     * @param out 目录响应。
     * @param byLayer 分层索引。
     */
    @SuppressWarnings("unchecked")
    private static void assertMechanisms(Map<String, Object> out,
            Map<String, List<Map<String, Object>>> byLayer) {
        int llmJudge = 0;
        for (List<Map<String, Object>> items : byLayer.values()) {
            for (Map<String, Object> it : items) {
                assertTrue(it.get("mechanism") instanceof String
                        && MECHANISMS.contains(it.get("mechanism")),
                    "条目 mechanism 键（deterministic/llm_judge）：" + it);
                if ("llm_judge".equals(it.get("mechanism"))) {
                    llmJudge++;
                }
            }
        }
        assertEquals(4, llmJudge, "LLM 研判条目恰四项（报告级 3+语义层通读审查 1）");
        Map<String, String> mechanismByRuleType = (Map<String, String>) out.get("mechanismByRuleType");
        assertEquals(42, mechanismByRuleType.size(), "与 layerByRuleType 同构同键集");
        for (String t : List.of("global_consistency", "consistency_note_required",
            "cross_chapter_contradiction", "holistic_review")) {
            assertEquals("llm_judge", mechanismByRuleType.get(t), t);
        }
        for (String t : List.of("cross_chapter_number", "topic_source_consistency",
            "rail_too_short", "metric_loser_value", "citation_whitelist", "completeness_check")) {
            assertEquals("deterministic", mechanismByRuleType.get(t), t);
        }
        Map<String, String> mechanismNames = (Map<String, String>) out.get("mechanismNames");
        assertEquals("确定性", mechanismNames.get("deterministic"), "机制名图例下发");
        assertEquals("LLM 研判", mechanismNames.get("llm_judge"), "机制名图例下发");
        Map<String, String> layerIntents = (Map<String, String>) out.get("layerIntents");
        assertEquals(4, layerIntents.size(), "层叙事图例（D4）四层全下发");
        assertEquals("对照章节 skill 要求逐章反查", layerIntents.get("chapter_level"));
        assertEquals("通篇对应性与一致性（数据/叙述/来源/矛盾）", layerIntents.get("report_level"));
        assertEquals("模型通读·通用惯例与开放发现", layerIntents.get("semantic_judge"));
        assertEquals("写回时自动检查", layerIntents.get("write_rail"));
    }

    /**
     * 取字符串字段，非字符串直接判失败。
     *
     * @param value 字段值。
     * @param message 失败信息。
     * @return 字符串值。
     */
    private static String requireText(Object value, String message) {
        return value instanceof String text ? text : fail(message);
    }

    /**
     * 四层扫描结果。
     *
     * @param total 条目总数。
     * @param writeRail 生成期 rail 条目数。
     * @param byLayer 分层索引。
     */
    private record LayerScan(int total, int writeRail, Map<String, List<Map<String, Object>>> byLayer) {
    }

    @Test
    void agentIdRequired_blankRejected() {
        QaCatalogController c = new QaCatalogController();
        assertEquals(Map.of("error", "agentId 必填"), c.catalog(" "));
        assertEquals(Map.of("error", "agentId 必填"), c.catalog(null));
    }
}

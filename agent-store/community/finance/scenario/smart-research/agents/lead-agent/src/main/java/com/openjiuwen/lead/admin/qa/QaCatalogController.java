/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.qa;

import com.openjiuwen.framework.quality.catalog.QaCatalog;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 检查项目录端点（spec：质检透明化与免输入操作 2026-10-08；三层定名对齐 2026-10-09）——
 * 「我们查了啥」的前端数据源。
 * 
 * <p>下发 {@link QaCatalog} 全目录，双视图（均为后端单源，前端零硬编码——跨栈字面量契约铁律）：
 * <ul>
 *   <li><b>layers</b>（主分组，FRC 对外定名 章级/报告级/语义通读+生成期旁路，2026-10-09 用户
 *       拍板，2026-10-12 层名统一第三层「语义通读」）：层 → 条目[{ruleType,name,desc,category,categoryName}]——目录 Modal 按此分组
 *       渲染；条目带六分类归属（category/categoryName）供项内小签；面板规则判定/语义通读拆桶
 *       取 semantic_judge 层条目集。</li>
 *   <li><b>categories</b>（六分类图例，key+name）：面板批次分类小签与入口「X 类」计数用。</li>
 *   <li><b>layerByRuleType</b>（ruleType → 层 key 全量映射，含非目录复核类型
 *       metric_loser_value 等）：面板 legacy 钻取事件（artifact.layer 缺席）归层反查——
 *       {@link QaCatalog#layerIndex()} 单源，未知键前端兜底章级（镜像 layerOf）。</li>
 *   <li><b>机制三视图</b>（Phase A D2/T5，spec 质检三层归属回归初衷与通读审查判官
 *       2026-10-12——层与机制两轴正交）：条目 {@code mechanism} 字段 +
 *       <b>mechanismByRuleType</b>（ruleType → 机制 key 全量映射，与 layerByRuleType
 *       同构，{@link QaCatalog#mechanismIndex()} 单源——面板行级机制小签「仅 LLM 研判
 *       条目显示」按 ruleType 反查用）+ <b>mechanismNames</b>（确定性/LLM 研判图例）+
 *       <b>layerIntents</b>（层叙事图例——层=范围×对照锚点，D4）。</li>
 * </ul>
 * 
 * <p>目录是<b>静态声明</b>非会话数据（两条链所有场景共用同一套检查项字典），agentId 仅作必填
 * 归属校验防无主查询（口径同 {@code EventLogController}；不做 capabilities 勾选门控——目录是
 * 披露面不是能力开关）。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/qa-catalog")
public class QaCatalogController {
    /**
     * 全量检查项目录。
     *
     * @param agentId 智能体 id（必填，归属校验）
     * @return {agentId, layers:[{key,name,subtitle,items:[{ruleType,name,desc,category,
     *         categoryName,mechanism}]}], categories:[{key,name}], layerByRuleType:{ruleType→layerKey},
     *         mechanismByRuleType:{ruleType→mechanismKey}, mechanismNames:{key→名},
     *         layerIntents:{layerKey→层叙事}}
     */
    @GetMapping
    public Map<String, Object> catalog(@RequestParam String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return Map.of("error", "agentId 必填");
        }
        List<Map<String, Object>> layers = buildLayers();
        List<Map<String, Object>> categories = buildCategories();
        return Map.of(
                "agentId", agentId,
                "layers", layers,
                "categories", categories,
                "layerByRuleType", QaCatalog.layerIndex(),
                "mechanismByRuleType", QaCatalog.mechanismIndex(),
                "mechanismNames", QaCatalog.MECHANISM_NAMES,
                "layerIntents", QaCatalog.LAYER_INTENTS
        );
    }

    /**
     * 构建三层视图（每层挂同层条目）。
     *
     * @return 层视图列表。
     */
    private static List<Map<String, Object>> buildLayers() {
        List<Map<String, Object>> layers = new ArrayList<>();
        for (Map.Entry<String, String> e : QaCatalog.LAYER_NAMES.entrySet()) {
            layers.add(layerEntry(e.getKey(), e.getValue()));
        }
        return layers;
    }

    /**
     * 构建单层视图（六分类归属注入层视图条目）。
     *
     * @param layerKey 层 key。
     * @param layerName 层名称。
     * @return 层视图。
     */
    private static Map<String, Object> layerEntry(String layerKey, String layerName) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map.Entry<QaCatalog.CheckCategory, List<QaCatalog.CatalogItem>> ce
                : QaCatalog.catalog().entrySet()) {
            for (QaCatalog.CatalogItem it : ce.getValue()) {
                if (layerKey.equals(it.layer())) {
                    items.add(itemEntry(ce.getKey(), it));
                }
            }
        }
        return Map.of(
                "key", layerKey,
                "name", layerName,
                "subtitle", QaCatalog.LAYER_SUBTITLES.get(layerKey),
                "items", items
        );
    }

    /**
     * 构建单个检查项视图。
     *
     * @param cat 所属六分类。
     * @param it 检查项。
     * @return 检查项视图。
     */
    private static Map<String, Object> itemEntry(QaCatalog.CheckCategory cat, QaCatalog.CatalogItem it) {
        return Map.of(
                "ruleType", it.ruleType(),
                "name", it.nameCn(),
                "desc", it.desc(),
                "category", cat.key(),
                "categoryName", cat.nameCn(),
                "mechanism", it.mechanism()
        );
    }

    /**
     * 构建六分类图例（有条目的才发——供面板小签/入口计数；Modal 不再按六分类分组）。
     *
     * @return 分类图例列表。
     */
    private static List<Map<String, Object>> buildCategories() {
        List<Map<String, Object>> categories = new ArrayList<>();
        for (Map.Entry<QaCatalog.CheckCategory, List<QaCatalog.CatalogItem>> ce
                : QaCatalog.catalog().entrySet()) {
            if (!ce.getValue().isEmpty()) {
                categories.add(Map.of(
                        "key", ce.getKey().key(),
                        "name", ce.getKey().nameCn()
                ));
            }
        }
        return categories;
    }
}

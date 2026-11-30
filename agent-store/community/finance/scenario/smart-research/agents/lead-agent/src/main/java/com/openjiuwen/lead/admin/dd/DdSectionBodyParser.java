/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.dd;

import com.openjiuwen.framework.structure.SectionBodyUtil;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 尽调（DD）章正文段解析器 —— 编号小节标题缺失时的序号兜底。
 * 
 * <p>DD 报告正文实测（2026-09-16 真会话 8 章全量）：通篇使用无编号 markdown 标题
 * （如 {@code ## 综合信用风险分析}），{@link SectionBodyUtil#sectionBodiesById}
 * 按「N.M 编号」索引切不到任何段 → 段级规则全部诚实跳过、结论栏位（§5.4）读不到。
 * 本解析器兜底：编号索引非空时原样返回（真有编号标题的正文不受影响）；否则把每个
 * 标题块按出现顺序编序号（第 i 块 → key {@code "i"}），零标题时整章落 {@code "1"}。</p>
 * 
 * <p>诚实性边界：序号键只供<b>章级读回</b>（推导图结论栏位 fallback，spec.conclusionFields
 * 次位）；段级规则（word_range/required_key_points）语义是「按 schema 声明的段」，
 * 正文无段结构时降级到整章评估会产出误导性判定（如 [200,400] 对 1182 字整章），
 * 故维持跳过不兜底——跳过 ≠ 未检查，折叠区如实披露。</p>
 *
 * @author framework-sdk（DD 场景层）
 * @since v1.0.0
 */
public final class DdSectionBodyParser {
    private DdSectionBodyParser() {
    }

    /**
     * 编号索引优先；无编号标题 → 标题块按顺序编号；零标题 → 整章落 "1"。 
     *
     * @param content 内容。
     * @return 返回解析的结果。
     */
    public static Map<String, String> parse(String content) {
        Map<String, String> numbered = content == null ? Map.of() : SectionBodyUtil.sectionBodiesById(content);
        if (!numbered.isEmpty()) {
            return numbered;
        }

        Map<String, String> out = new LinkedHashMap<>();
        if (content == null || content.isBlank()) {
            return out;
        }
        Map<String, String> blocks = SectionBodyUtil.splitByHeadings(content);
        int i = 1;
        for (Map.Entry<String, String> e : blocks.entrySet()) {
            if (!e.getValue().isBlank()) {
                out.put(String.valueOf(i++), e.getValue());
            }
        }
        if (out.isEmpty()) {
            out.put("1", content.trim());
        }
        return out;
    }
}

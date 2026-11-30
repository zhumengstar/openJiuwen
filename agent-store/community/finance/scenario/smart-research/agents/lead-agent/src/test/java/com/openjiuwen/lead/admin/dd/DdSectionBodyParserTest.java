/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.dd;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DdSectionBodyParser 红绿测试 —— DD 正文段解析兜底语义。
 *
 * <p>2026-09-16 真会话实证：DD 8 章正文通篇无「N.M 编号」小节标题，
 * {@code SectionBodyUtil.sectionBodiesById} 切不到任何段。解析器兜底：
 * 编号索引优先原样返回；无编号标题块按顺序编序号；零标题整章落 "1"。</p>
 */
class DdSectionBodyParserTest {
    @Test
    void numberedSectionsPassThroughUnchanged() {
        String content = """
                ### 5.1 对公客户概况

                客户为苏州某制造企业。

                ### 5.4 客户分类（综合判断）

                综合判断该客户属于中等风险类别。
                """;
        Map<String, String> out = DdSectionBodyParser.parse(content);
        assertEquals(2, out.size());
        assertEquals("客户为苏州某制造企业。", out.get("5.1"));
        assertTrue(out.get("5.4").contains("综合判断该客户属于中等风险类别"));
    }

    @Test
    void unnumberedHeadingBlocksGetOrdinalKeys() {
        String content = """
                ## 综合信用风险分析

                该客户整体风险可控。

                ## 评级建议

                建议授信额度维持现状。
                """;
        Map<String, String> out = DdSectionBodyParser.parse(content);
        // 无编号标题块按出现顺序编序号（真会话 DD 正文形态）
        assertEquals(2, out.size());
        assertEquals("该客户整体风险可控。", out.get("1"));
        assertEquals("建议授信额度维持现状。", out.get("2"));
    }

    @Test
    void emptyHeadingBodySkippedWithoutConsumingOrdinal() {
        String content = "## 甲\n\n正文A\n\n## 乙\n\n## 丙\n\n正文C";
        Map<String, String> out = DdSectionBodyParser.parse(content);
        // 空标题块不占序号：乙（空 body）跳过，丙仍编 "2"
        assertEquals(2, out.size());
        assertEquals("正文A", out.get("1"));
        assertEquals("正文C", out.get("2"));
    }

    @Test
    void zeroHeadingsWholeChapterFallsIntoSingleBlock() {
        Map<String, String> out = DdSectionBodyParser.parse("没有标题的整章正文，直接落单块。");
        assertEquals(1, out.size());
        assertEquals("没有标题的整章正文，直接落单块。", out.get("1"));
    }

    @Test
    void blankOrNullContentYieldsEmptyMap() {
        assertTrue(DdSectionBodyParser.parse(null).isEmpty());
        assertTrue(DdSectionBodyParser.parse("   \n  ").isEmpty());
    }
}

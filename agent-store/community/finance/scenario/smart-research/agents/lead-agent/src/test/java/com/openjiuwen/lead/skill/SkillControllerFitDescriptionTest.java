/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.skill;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link SkillController#fitDescription(String)}：DB description 列（512）边界收敛。
 * 背景：预置种子 consulting-analysis 的 frontmatter 描述 636 字，INSERT 实爆
 * varchar(512)（Data truncation）；入库列仅展示用，运行时匹配读 zip 原文，截断无损。
 */
class SkillControllerFitDescriptionTest {
    @Test
    void nullBecomesEmptyString() {
        assertEquals("", SkillController.fitDescription(null));
    }

    @Test
    void shortTextKeptAsIs() {
        assertEquals("通用写作技能包描述", SkillController.fitDescription("通用写作技能包描述"));
    }

    @Test
    void boundary512KeptAsIs() {
        String s = "a".repeat(512);
        assertEquals(512, SkillController.fitDescription(s).length());
        assertEquals(s, SkillController.fitDescription(s));
    }

    @Test
    void tooLongTruncatedTo512() {
        String s636 = "b".repeat(636);   // 预置种子实际长度
        String out = SkillController.fitDescription(s636);
        assertEquals(512, out.length());
        assertEquals(s636.substring(0, 512), out);
    }
}

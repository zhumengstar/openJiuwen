/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.conversation;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * selected_kb 列存储格式红绿锁（统一知识库多选 2026-10-09）：
 * 写侧 {@link ConversationService#boundKbsToJson}（JSON 数组串），
 * 读侧 {@link ConversationService#parseBoundKbNames}（JSON 数组 → 列表；
 * legacy 单值（2026-10 单选时期落库形态）→ 单元素列表；null/空白/脏 JSON → 空列表）。
 *
 * <p>脏数据防御语义：解析失败返回空列表 = 不并入未知库（绝不让一条脏 selected_kb
 * 把检索名单炸掉或串库——隔离语义优先）。
 */
class ConversationServiceSelectedKbTest {
    @Test
    void parseJsonArray_multipleElementsKeepOrder() {
        assertEquals(List.of("user:示例资料库", "智能研调", "投标书知识库"),
                ConversationService.parseBoundKbNames("[\"user:示例资料库\",\"智能研调\",\"投标书知识库\"]"),
                "多选绑定集原样解析，保绑定序");
    }

    @Test
    void parseLegacySingleValue_singleElementCompatible() {
        // 2026-10 单选时期落库的存量行（无 '[' 前缀）——零迁移兼容读
        assertEquals(List.of("user:客户A资料库"),
                ConversationService.parseBoundKbNames("user:客户A资料库"));
        assertEquals(List.of("行业政策"),
                ConversationService.parseBoundKbNames(" 行业政策 "), "首尾空白 trim");
    }

    @Test
    void parseBlankAndDirty_emptyListGuard() {
        assertEquals(List.of(), ConversationService.parseBoundKbNames(null));
        assertEquals(List.of(), ConversationService.parseBoundKbNames("  "));
        assertEquals(List.of(), ConversationService.parseBoundKbNames("[脏JSON"),
                "脏 JSON → 空表（不并入未知库，不抛异常）");
    }

    @Test
    void parseBlankElementsInsideArray_filtered() {
        assertEquals(List.of("智能研调"),
                ConversationService.parseBoundKbNames("[\"智能研调\",\"\"]"),
                "数组内空串/null 元素过滤（防脏绑定撑出空路由名）");
    }

    @Test
    void roundTrip_writeSideSerialize_readSideRestore() {
        List<String> bound = List.of("user:示例资料库", "行业政策");
        assertEquals(bound,
                ConversationService.parseBoundKbNames(ConversationService.boundKbsToJson(bound).orElse(null)),
                "boundKbsToJson → parseBoundKbNames roundtrip 恒等（写读同一存储契约）");
    }

    @Test
    void writeSide_emptySet_null() {
        assertTrue(ConversationService.boundKbsToJson(List.of()).isEmpty(),
                "空绑定集不产生存储值（空=未绑定，与「不勾库」语义一致）");
    }
}

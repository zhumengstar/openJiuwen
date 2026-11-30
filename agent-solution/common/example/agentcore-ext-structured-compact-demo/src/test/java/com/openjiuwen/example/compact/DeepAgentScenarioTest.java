/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.compact;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;

import org.junit.jupiter.api.Test;

/**
 * Checks that the shopping journey requires information from the old conversation.
 *
 * @since 2026-10-16
 */
class DeepAgentScenarioTest {
    @Test
    void historyImportRejectsIncompatibleCallbackBeforeAccessingSession() {
        AgentCallbackContext callback = AgentCallbackContext.builder().build();
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> new ShoppingHistoryRail().beforeInvoke(callback));
        assertEquals("shopping history requires a ReActAgent callback", failure.getMessage());
    }

    @Test
    void originalShoppingConstraintsOccurOnlyInTheOldestUserTurn() throws Exception {
        var messages = DemoHistory.create();
        assertTrue(messages.get(0).getContentAsString().contains("洗衣机"));
        assertTrue(messages.get(0).getContentAsString().contains("3000"));
        for (String constraint : java.util.List.of("3000", "60", "55")) {
            assertEquals(1, messages.stream().filter(UserMessage.class::isInstance)
                    .filter(message -> message.getContentAsString().contains(constraint)).count());
            assertTrue(messages.get(0).getContentAsString().contains(constraint));
        }
    }
    @Test
    void catalogReadsKeepAllCandidates() throws Exception {
        var catalog = new ProductCatalog();
        assertEquals(4, catalog.search("洗衣机").get("products").size());
        assertEquals(2899, catalog.details("A", "basic").get("price_yuan").asInt());
        assertEquals(60, catalog.details("B", "basic").get("depth_cm").asInt());
        assertEquals(3299, catalog.details("C", "basic").get("price_yuan").asInt());
        assertEquals(62, catalog.details("D", "basic").get("width_cm").asInt());
        assertThrows(IllegalArgumentException.class, () -> catalog.details("unknown", "basic"));
        assertThrows(IllegalArgumentException.class, () -> catalog.details("A", "unknown"));
    }
}

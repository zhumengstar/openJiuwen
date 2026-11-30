/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.compact;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * A shopping conversation whose original requirements occur only in its oldest turn.
 * Historical tool exchanges are fixtures, not live tool executions.
 *
 * @since 2026-10-16
 */
final class DemoHistory {
    private DemoHistory() {
    }

    static List<BaseMessage> create() throws IOException {
        ProductCatalog catalog = new ProductCatalog();
        List<BaseMessage> history = new ArrayList<>();
        history.add(UserMessage.builder().role("user")
                .content("我想买一台家用洗衣机，预算不超过3000元，机身宽度不超过60厘米，深度不超过55厘米。这三个都是硬性要求。先帮我看看，暂时不要下结论。").build());
        history.add(
                AssistantMessage.builder().role("assistant").content("好的，先了解候选商品、使用评价和安装注意事项，最后再按你的原始要求筛选。").build());
        history.add(UserMessage.builder().role("user").content("先看看有哪些洗衣机候选。").build());
        exchange(history, "search", "search_products", "{\"category\":\"洗衣机\"}", catalog.search("洗衣机").toString());
        history.add(AssistantMessage.builder().role("assistant").content("目录有A、B、C、D四款，接下来分别了解。").build());
        for (String id : List.of("A", "B", "C", "D")) {
            history.add(UserMessage.builder().role("user").content("请介绍" + id + "款的基本参数和使用评价，先保留原始资料。").build());
            exchange(history, id + "-basic", "get_product_details", arguments(id, "basic"),
                    catalog.details(id, "basic").toString());
            exchange(history, id + "-reviews", "get_product_details", arguments(id, "reviews"),
                    catalog.details(id, "reviews").toString());
            history.add(AssistantMessage.builder().role("assistant").content("已读取" + id + "款资料和评价，暂不做最终推荐。").build());
        }
        history.add(UserMessage.builder().role("user").content("平时主要洗日常衣物和床单，被套应该怎样装载？").build());
        history.add(
                AssistantMessage.builder().role("assistant").content("先看洗标，床单被套抖开后装载，避免单件厚重织物偏载；额定容量不等于塞满滚筒。").build());
        for (String section : List.of("noise", "installation")) {
            history.add(UserMessage.builder().role("user")
                    .content("再看看这几款的" + ("noise".equals(section) ? "噪声和调平" : "安装和日常维护") + "资料。").build());
            for (String id : List.of("A", "B", "C", "D")) {
                exchange(history, id + "-" + section, "get_product_details", arguments(id, section),
                        catalog.details(id, section).toString());
            }
            history.add(AssistantMessage.builder().role("assistant")
                    .content("已整理各款相关资料。安装仍需现场确认水电、排水和开门空间，商品尺寸不能代替现场勘察。").build());
        }
        history.add(UserMessage.builder().role("user").content("资料先看到这里，我稍后再决定。").build());
        history.add(AssistantMessage.builder().role("assistant").content("好的，尚未下单，也未给出最终选择。").build());
        return List.copyOf(history);
    }

    private static String arguments(String id, String section) {
        return "{\"product_id\":\"" + id + "\",\"section\":\"" + section + "\"}";
    }

    private static void exchange(List<BaseMessage> history, String id, String name, String arguments, String result) {
        AssistantMessage assistant = AssistantMessage.builder().role("assistant").content("")
                .toolCalls(List.of(ToolCall.builder().id(id).type("function").name(name).arguments(arguments).build()))
                .build();
        history.add(assistant);
        history.add(ToolMessage.builder().role("tool").content(result).toolCallId(id).build());
    }
}

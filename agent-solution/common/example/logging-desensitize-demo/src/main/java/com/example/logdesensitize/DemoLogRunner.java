/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.example.logdesensitize;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

/**
 * 演示入口：应用启动完成后输出三类日志，直观展示脱敏效果。
 *
 * <ul>
 *   <li>a) 模拟框架体系日志（agent-core 的 LLM/Agent 日志，含用户输入回显）</li>
 *   <li>b) 模拟裸 SLF4J 旁路日志（框架直接以类名获取 logger 打日志的场景）</li>
 *   <li>c) 普通业务日志（无敏感内容，确认不脱敏不误伤）</li>
 * </ul>
 *
 * @since 2026-09-18
 */
@Component
public class DemoLogRunner implements CommandLineRunner {
    private static final String ID_CARD_JSON =
            "{\"role\":\"user\",\"content\":\"我的身份证号是 110101199001011234\"}";

    @Override
    public void run(String... args) {
        // a) 模拟框架体系日志（对应 agent-core 的 Loggers.LLM / Loggers.AGENT）
        Logger llm = LoggerFactory.getLogger("com.openjiuwen.core.common.logging.Loggers$LLM");
        llm.info("[DEMO-A-LLM] {}", ID_CARD_JSON);
        llm.info("[DEMO-A-LLM] password=MySecret123"); // NOSONAR: java:S2068 - demo 假口令，演示脱敏

        // b) 模拟裸 SLF4J 旁路（对应 BaseModelClient 直接打日志的场景）
        Logger bypass = LoggerFactory.getLogger(
                "com.openjiuwen.core.foundation.llm.model_clients.BaseModelClient");
        bypass.info("[DEMO-B-BYPASS] {}", ID_CARD_JSON);
        bypass.info("[DEMO-B-BYPASS] password=MySecret123"); // NOSONAR: java:S2068 - demo 假口令，演示脱敏

        // c) 普通业务日志（无敏感内容，确认不误伤）
        Logger biz = LoggerFactory.getLogger("com.example.logdesensitize.BizLog");
        biz.info("[DEMO-C-NORMAL] 用户查询产品列表成功，共返回 3 条记录");
    }
}

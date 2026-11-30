/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.example.logdesensitize;

import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 日志脱敏演示应用入口。
 *
 * <p>演示要点：应用层（用户自己的 Spring Boot 应用）通过包装 logback Layout
 * 实现全局日志脱敏，不修改任何框架/SDK 代码。详见 README.md。
 *
 * @since 2026-09-18
 */
@SpringBootApplication
public class LogDesensitizeDemoApplication {
    public static void main(String[] args) {
        // 启动窗口演示：脱敏包装在 ContextRefreshedEvent 时才生效，
        // 此处的日志早于该事件，预期不脱敏（见 README「已知限制」一节）。
        LoggerFactory.getLogger("com.example.logdesensitize.StartupWindowProbe")
                .info("[DEMO-EARLY] 启动窗口日志: 身份证 "
                        + "110101199001011234, password=EarlySecret456"); // NOSONAR: java:S2068 - demo 假口令
        SpringApplication.run(LogDesensitizeDemoApplication.class, args);
    }
}

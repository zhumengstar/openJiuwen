/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.examples.react.service;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Runtime 服务入口；扫描共同根包下的 agent/service 分层。
 *
 * @since 2026-09-24
 */
@SpringBootApplication(scanBasePackages = "com.openjiuwen.examples.react")
public class ReactAgentApplication {
    /**
     * Spring Boot 入口：启动运行时进程。
     *
     * @param args 命令行参数
     */
    public static void main(String[] args) {
        SpringApplication.run(ReactAgentApplication.class, args);
    }
}

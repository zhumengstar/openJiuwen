/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.acme.notes.service;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Starts the minimal Agent service and scans the shared business root package.
 *
 * @since 2026-09-24
 */
@SpringBootApplication(scanBasePackages = "com.acme.notes")
public class NotesAgentApplication {
    /**
     * Spring Boot 入口：启动运行时进程。
     *
     * @param args 命令行参数
     */
    public static void main(String[] args) {
        SpringApplication.run(NotesAgentApplication.class, args);
    }
}

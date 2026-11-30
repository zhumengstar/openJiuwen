/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.examples.workflow.service;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Starts the WorkflowAgent service.
 *
 * @since 2026-09-24
 */
@SpringBootApplication(scanBasePackages = "com.openjiuwen.examples.workflow")
public class PipelineApplication {
    /**
     * Spring Boot 入口：启动运行时进程。
     *
     * @param args 命令行参数
     */
    public static void main(String[] args) {
        SpringApplication.run(PipelineApplication.class, args);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multiagent.sit.service;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * FEAT-031 §5 deterministic multi-agent group SIT fixture.
 *
 * <p>Application 属 runtime 程序级服务层；组件扫描根包显式设为业务根包。
 *
 * @since 0.1.1
 */
@SpringBootApplication(scanBasePackages = "com.openjiuwen.example.multiagent.sit")
public class MultiAgentGroupSitApplication {
    /**
     * Entry point.
     *
     * @param args command line arguments
     */
    public static void main(String[] args) {
        SpringApplication.run(MultiAgentGroupSitApplication.class, args);
    }
}

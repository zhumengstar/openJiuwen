/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * WealthPilot Spring Boot entrypoint.
 *
 * @since 2026
 */
@SpringBootApplication(scanBasePackages = "com.wealthpilot")
public class WealthPilotApplication {
    /**
     * main.
     *
     * @param args args
     */
    public static void main(String[] args) {
        SpringApplication.run(WealthPilotApplication.class, args);
    }
}

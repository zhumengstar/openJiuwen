/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.sit.service;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Runtime entry point for the FEAT-031 Studio IR SIT fixture.
 *
 * @since 2026-09-28
 */
@SpringBootApplication(scanBasePackages = "com.openjiuwen.example.studiodsl.sit")
public class StudioDslIrSitApplication {
    /**
     * Starts the managed A2A fixture.
     *
     * @param args command-line arguments
     */
    public static void main(String[] args) {
        SpringApplication.run(StudioDslIrSitApplication.class, args);
    }
}

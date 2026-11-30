/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.controllerir;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Spring Boot entry of the controller-IR demo — the group itself is assembled from the offline
 * bundle (FEAT-031 §7) and served by the java-runtime (agent-service-app + JiuwenCoreAgentHandler).
 *
 * @since 0.1.1
 */
@SpringBootApplication
public class StudioDslControllerIrApplication {
    /**
     * main.
     *
     * @param args command line args
     */
    public static void main(String[] args) {
        SpringApplication.run(StudioDslControllerIrApplication.class, args);
    }
}

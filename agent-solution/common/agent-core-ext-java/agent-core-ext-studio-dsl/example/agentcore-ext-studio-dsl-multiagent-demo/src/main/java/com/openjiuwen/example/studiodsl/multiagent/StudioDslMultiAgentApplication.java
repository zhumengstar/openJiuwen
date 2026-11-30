/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.multiagent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Spring Boot entrypoint of the studio-dsl multi-agent group demo (FEAT-031 §5).
 *
 * <p>Hosts the {@code agent-core-ext-studio-dsl} {@code HierarchicalAgentGroup} behind the
 * java-runtime ({@code agent-service-app} + {@code JiuwenCoreAgentHandler}) and exposes it
 * through the A2A endpoints {@code SendMessage} / {@code SendStreamingMessage} on {@code /a2a/}.</p>
 *
 * @since 0.1.1
 */
@SpringBootApplication
public class StudioDslMultiAgentApplication {
    /**
     * main.
     *
     * @param args command line arguments
     * @since 0.1.1
     */
    public static void main(String[] args) {
        SpringApplication.run(StudioDslMultiAgentApplication.class, args);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.compact;

import com.openjiuwen.agents.contextcompression.StructuredCompactProcessorConfig;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;

/**
 * Example settings bound by Spring Boot; algorithm defaults and validation belong to the SDK config.
 *
 * @since 2026-10-20
 */
@ConfigurationProperties(prefix = "demo", ignoreUnknownFields = false)
public class DemoProperties {
    private Path workspace = Path.of("target/structured-compact/workspace");
    private boolean diagnostics;
    private int taskMaxTokens = 4096;
    private int summaryMaxTokens = 12000;
    private final StructuredCompactProcessorConfig compression = new StructuredCompactProcessorConfig();

    public DemoProperties() {
        compression.setTriggerTotalTokens(22000);
    }

    public Path getWorkspace() {
        return workspace;
    }

    public void setWorkspace(Path workspace) {
        this.workspace = workspace;
    }

    public boolean isDiagnostics() {
        return diagnostics;
    }

    public void setDiagnostics(boolean diagnostics) {
        this.diagnostics = diagnostics;
    }

    public int getTaskMaxTokens() {
        return taskMaxTokens;
    }

    public void setTaskMaxTokens(int taskMaxTokens) {
        this.taskMaxTokens = taskMaxTokens;
    }

    public int getSummaryMaxTokens() {
        return summaryMaxTokens;
    }

    public void setSummaryMaxTokens(int summaryMaxTokens) {
        this.summaryMaxTokens = summaryMaxTokens;
    }

    public StructuredCompactProcessorConfig getCompression() {
        return compression;
    }

    void validate() {
        if (workspace == null || workspace.toString().isBlank()) {
            throw new IllegalArgumentException("demo.workspace must not be empty");
        }
        if (taskMaxTokens <= 0 || summaryMaxTokens <= 0) {
            throw new IllegalArgumentException("demo task-max-tokens and summary-max-tokens must be positive");
        }
        // This example shares Runtime's resolved model connection for both purposes.
        if (compression.getModel() != null || compression.getModelClient() != null) {
            throw new IllegalArgumentException("configure the model through openjiuwen.service.llm");
        }
        compression.validate();
    }
}

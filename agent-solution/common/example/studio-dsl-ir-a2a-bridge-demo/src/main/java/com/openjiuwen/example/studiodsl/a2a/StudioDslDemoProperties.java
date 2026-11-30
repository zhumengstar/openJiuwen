/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.a2a;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.NestedConfigurationProperty;

/**
 * Demo toggles for smoke-on-startup against the in-process Handler.
 *
 * @since 0.1.1
 */
@ConfigurationProperties(prefix = "openjiuwen.demo.studio-dsl")
public class StudioDslDemoProperties {
    private boolean smokeOnStartup = false;
    private String smokeQuery = "请帮我查一下账户 6222****8899 的余额";

    @NestedConfigurationProperty
    private StudioDslLlmProperties llm = new StudioDslLlmProperties();

    /**
     * Whether to run Handler smoke and exit after ApplicationReady.
     *
     * @return true when smoke-on-startup is enabled
     */
    public boolean isSmokeOnStartup() {
        return smokeOnStartup;
    }

    /**
     * Sets smoke-on-startup toggle.
     *
     * @param smokeOnStartup true to smoke then exit
     */
    public void setSmokeOnStartup(boolean smokeOnStartup) {
        this.smokeOnStartup = smokeOnStartup;
    }

    /**
     * User query text used by smoke runner.
     *
     * @return smoke query string
     */
    public String getSmokeQuery() {
        return smokeQuery;
    }

    /**
     * Sets smoke query text.
     *
     * @param smokeQuery user message for smoke
     */
    public void setSmokeQuery(String smokeQuery) {
        this.smokeQuery = smokeQuery;
    }

    /**
     * Nested LLM credential properties.
     *
     * @return LLM properties bean
     */
    public StudioDslLlmProperties getLlm() {
        return llm;
    }

    /**
     * Sets nested LLM properties.
     *
     * @param llm LLM properties
     */
    public void setLlm(StudioDslLlmProperties llm) {
        this.llm = llm;
    }
}

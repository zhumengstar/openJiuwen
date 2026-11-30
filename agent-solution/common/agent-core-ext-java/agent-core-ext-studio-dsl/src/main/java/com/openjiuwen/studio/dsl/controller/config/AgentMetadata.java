/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.config;

/**
 * Agent metadata of a controller agent, mirroring the Python
 * {@code jiuwen/controller/common/config.py:AgentMetaData} dataclass.
 *
 * @since 0.1.1
 */
public class AgentMetadata {
    private String id;
    private String name;
    private String description;
    private String intentName;
    private String intentDescription;
    private String irPath;
    private String mode = "Controller";

    /**
     * id.
     *
     * @return agent id
     * @since 0.1.1
     */
    public String getId() {
        return id;
    }

    /**
     * Sets id.
     *
     * @param id agent id
     * @since 0.1.1
     */
    public void setId(String id) {
        this.id = id;
    }

    /**
     * name.
     *
     * @return agent name
     * @since 0.1.1
     */
    public String getName() {
        return name;
    }

    /**
     * Sets name.
     *
     * @param name agent name
     * @since 0.1.1
     */
    public void setName(String name) {
        this.name = name;
    }

    /**
     * description.
     *
     * @return agent description
     * @since 0.1.1
     */
    public String getDescription() {
        return description;
    }

    /**
     * Sets description.
     *
     * @param description agent description
     * @since 0.1.1
     */
    public void setDescription(String description) {
        this.description = description;
    }

    /**
     * intentName.
     *
     * @return intent name
     * @since 0.1.1
     */
    public String getIntentName() {
        return intentName;
    }

    /**
     * Sets intentName.
     *
     * @param intentName intent name
     * @since 0.1.1
     */
    public void setIntentName(String intentName) {
        this.intentName = intentName;
    }

    /**
     * intentDescription.
     *
     * @return intent description
     * @since 0.1.1
     */
    public String getIntentDescription() {
        return intentDescription;
    }

    /**
     * Sets intentDescription.
     *
     * @param intentDescription intent description
     * @since 0.1.1
     */
    public void setIntentDescription(String intentDescription) {
        this.intentDescription = intentDescription;
    }

    /**
     * irPath.
     *
     * @return IR path, used for agent example caching
     * @since 0.1.1
     */
    public String getIrPath() {
        return irPath;
    }

    /**
     * Sets irPath.
     *
     * @param irPath IR path
     * @since 0.1.1
     */
    public void setIrPath(String irPath) {
        this.irPath = irPath;
    }

    /**
     * mode.
     *
     * @return agent mode, defaults to {@code "Controller"}
     * @since 0.1.1
     */
    public String getMode() {
        return mode;
    }

    /**
     * Sets mode.
     *
     * @param mode agent mode
     * @since 0.1.1
     */
    public void setMode(String mode) {
        this.mode = mode == null ? "Controller" : mode;
    }
}

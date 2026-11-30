/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Mutable overrides contributed before a system prompt is built. */
public class SystemPromptHookContext {
    @JsonProperty("home_dir")
    private String homeDir;
    @JsonProperty("skill_dir")
    private String skillDir;

    public String getHomeDir() { return homeDir; }
    public void setHomeDir(String value) { homeDir = value; }
    public String getSkillDir() { return skillDir; }
    public void setSkillDir(String value) { skillDir = value; }
}

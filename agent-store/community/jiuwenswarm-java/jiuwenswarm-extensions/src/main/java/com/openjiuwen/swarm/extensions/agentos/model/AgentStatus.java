/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.model;

/** AgentOS managed-agent lifecycle state. */
public enum AgentStatus {
    CREATING("creating"), READY("ready"), FAILED("failed"), DELETED("deleted");
    private final String value;
    AgentStatus(String value) { this.value = value; }
    public String value() { return value; }
}

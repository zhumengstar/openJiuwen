/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.context;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Workflow node runtime info, mirroring the Python
 * {@code jiuwen/controller/context_manager/workflow_context.py:NodeExecutionInfo} dataclass.
 *
 * @since 0.1.1
 */
public class NodeExecutionInfo {
    private String nodeId;
    private String nodeName;
    private String nodeType;
    private String executionId;
    private String workflowId;
    private String workflowName;

    /**
     * nodeId.
     *
     * @return node id
     * @since 0.1.1
     */
    public String getNodeId() {
        return nodeId;
    }

    /**
     * Sets nodeId.
     *
     * @param nodeId node id
     * @since 0.1.1
     */
    public void setNodeId(String nodeId) {
        this.nodeId = nodeId;
    }

    /**
     * nodeName.
     *
     * @return node name
     * @since 0.1.1
     */
    public String getNodeName() {
        return nodeName;
    }

    /**
     * Sets nodeName.
     *
     * @param nodeName node name
     * @since 0.1.1
     */
    public void setNodeName(String nodeName) {
        this.nodeName = nodeName;
    }

    /**
     * nodeType.
     *
     * @return node type
     * @since 0.1.1
     */
    public String getNodeType() {
        return nodeType;
    }

    /**
     * Sets nodeType.
     *
     * @param nodeType node type
     * @since 0.1.1
     */
    public void setNodeType(String nodeType) {
        this.nodeType = nodeType;
    }

    /**
     * executionId.
     *
     * @return execution id
     * @since 0.1.1
     */
    public String getExecutionId() {
        return executionId;
    }

    /**
     * Sets executionId.
     *
     * @param executionId execution id
     * @since 0.1.1
     */
    public void setExecutionId(String executionId) {
        this.executionId = executionId;
    }

    /**
     * workflowId.
     *
     * @return workflow id
     * @since 0.1.1
     */
    public String getWorkflowId() {
        return workflowId;
    }

    /**
     * Sets workflowId.
     *
     * @param workflowId workflow id
     * @since 0.1.1
     */
    public void setWorkflowId(String workflowId) {
        this.workflowId = workflowId;
    }

    /**
     * workflowName.
     *
     * @return workflow name
     * @since 0.1.1
     */
    public String getWorkflowName() {
        return workflowName;
    }

    /**
     * Sets workflowName.
     *
     * @param workflowName workflow name
     * @since 0.1.1
     */
    public void setWorkflowName(String workflowName) {
        this.workflowName = workflowName;
    }

    /**
     * Serialize to a map (snake_case keys).
     *
     * @return serializable map
     * @since 0.1.1
     */
    public Map<String, Object> toDict() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("node_id", nodeId);
        map.put("node_name", nodeName);
        map.put("node_type", nodeType);
        map.put("execution_id", executionId);
        map.put("workflow_id", workflowId);
        map.put("workflow_name", workflowName);
        return map;
    }

    /**
     * Deserialize from a map.
     *
     * @param map serialized map, may be null
     * @return restored info or empty
     * @since 0.1.1
     */
    public static Optional<NodeExecutionInfo> fromDict(Map<String, Object> map) {
        if (map == null) {
            return Optional.empty();
        }
        NodeExecutionInfo info = new NodeExecutionInfo();
        info.nodeId = str(map.get("node_id")).orElse(null);
        info.nodeName = str(map.get("node_name")).orElse(null);
        info.nodeType = str(map.get("node_type")).orElse(null);
        info.executionId = str(map.get("execution_id")).orElse(null);
        info.workflowId = str(map.get("workflow_id")).orElse(null);
        info.workflowName = str(map.get("workflow_name")).orElse(null);
        return Optional.of(info);
    }

    private static Optional<String> str(Object value) {
        return value == null ? Optional.empty() : Optional.of(String.valueOf(value));
    }
}

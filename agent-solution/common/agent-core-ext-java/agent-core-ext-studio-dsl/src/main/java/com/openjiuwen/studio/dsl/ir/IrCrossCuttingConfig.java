/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * FEAT-031 §4 cross-cutting execution config assembled from IR (I/O log level, stream switches,
 * Python cross-cutting). Semantics of tracing/streaming stay in {@code agent-core-java}; this object
 * carries the IR-declared fields so hosts can drive {@code TracerWorkflowUtils} / {@code
 * Workflow.stream()}.
 *
 * @since 0.1.1
 */
public final class IrCrossCuttingConfig {
    private final String workflowId;
    private final String workflowIoLogLevel;
    private final Boolean workflowStreamEnabled;
    private final Map<String, NodeCrossCutting> nodes;

    /**
     * Creates a new IrCrossCuttingConfig instance.
     *
     * @param workflowId String value
     * @param workflowIoLogLevel String value
     * @param workflowStreamEnabled Boolean value
     * @param nodes {@code Map<String, NodeCrossCutting>} value
     */
    public IrCrossCuttingConfig(
            String workflowId,
            String workflowIoLogLevel,
            Boolean workflowStreamEnabled,
            Map<String, NodeCrossCutting> nodes) {
        this.workflowId = workflowId == null ? "" : workflowId;
        this.workflowIoLogLevel = blankToOptional(workflowIoLogLevel).orElse(null);
        this.workflowStreamEnabled = workflowStreamEnabled;
        this.nodes =
                nodes == null
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(nodes));
    }

    /**
     * workflow id.
     *
     * @return String result
     */
    public String workflowId() {
        return workflowId;
    }

    /**
     * workflow io log level.
     *
     * @return String result
     */
    public String workflowIoLogLevel() {
        return workflowIoLogLevel;
    }

    /**
     * workflow stream enabled.
     *
     * @return Boolean result
     */
    public Boolean workflowStreamEnabled() {
        return workflowStreamEnabled;
    }

    /**
     * nodes.
     *
     * @return Map&lt;String, NodeCrossCutting&gt; result
     */
    public Map<String, NodeCrossCutting> nodes() {
        return nodes;
    }

    /**
     * node.
     *
     * @param nodeId String value
     * @return NodeCrossCutting result
     */
    public NodeCrossCutting node(String nodeId) {
        return nodes.get(nodeId);
    }

    /**
     * Returns whether stream enabled.
     *
     * @param nodeId String value
     * @return boolean result
     */
    public boolean isStreamEnabled(String nodeId) {
        NodeCrossCutting n = nodes.get(nodeId);
        if (n != null && n.streamEnabled() != null) {
            return n.streamEnabled();
        }
        return Boolean.TRUE.equals(workflowStreamEnabled);
    }

    /**
     * io log level.
     *
     * @param nodeId String value
     * @return String result
     */
    public String ioLogLevel(String nodeId) {
        NodeCrossCutting n = nodes.get(nodeId);
        if (n != null && n.ioLogLevel() != null && !n.ioLogLevel().isBlank()) {
            return n.ioLogLevel();
        }
        return workflowIoLogLevel;
    }

    /**
     * any stream enabled.
     *
     * @return boolean result
     */
    public boolean anyStreamEnabled() {
        if (Boolean.TRUE.equals(workflowStreamEnabled)) {
            return true;
        }
        for (NodeCrossCutting n : nodes.values()) {
            if (Boolean.TRUE.equals(n.streamEnabled())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Per-node cross-cutting fields assembled from IR.
     */
    public static final class NodeCrossCutting {
        private final String nodeId;
        private final String ioLogLevel;
        private final Boolean streamEnabled;
        private final Map<String, Object> pythonConfig;

        /**
         * Creates a new NodeCrossCutting instance.
         *
         * @param nodeId String value
         * @param ioLogLevel String value
         * @param streamEnabled Boolean value
         * @param pythonConfig Map&lt;String, Object&gt; value
         */
        public NodeCrossCutting(
                String nodeId,
                String ioLogLevel,
                Boolean streamEnabled,
                Map<String, Object> pythonConfig) {
            this.nodeId = nodeId == null ? "" : nodeId;
            this.ioLogLevel = blankToOptional(ioLogLevel).orElse(null);
            this.streamEnabled = streamEnabled;
            this.pythonConfig =
                    pythonConfig == null || pythonConfig.isEmpty()
                            ? Map.of()
                            : Collections.unmodifiableMap(new LinkedHashMap<>(pythonConfig));
        }

        /**
         * Returns the node id.
         *
         * @return node id
         */
        public String nodeId() {
            return nodeId;
        }

        /**
         * Returns the I/O log level.
         *
         * @return I/O log level, or null if unset
         */
        public String ioLogLevel() {
            return ioLogLevel;
        }

        /**
         * Returns whether stream is enabled.
         *
         * @return stream enabled flag, or null if unset
         */
        public Boolean streamEnabled() {
            return streamEnabled;
        }

        /**
         * Returns the python cross-cutting config map.
         *
         * @return python cross-cutting config map
         */
        public Map<String, Object> pythonConfig() {
            return pythonConfig;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof NodeCrossCutting that)) {
                return false;
            }
            return Objects.equals(nodeId, that.nodeId)
                    && Objects.equals(ioLogLevel, that.ioLogLevel)
                    && Objects.equals(streamEnabled, that.streamEnabled)
                    && Objects.equals(pythonConfig, that.pythonConfig);
        }

        @Override
        public int hashCode() {
            return Objects.hash(nodeId, ioLogLevel, streamEnabled, pythonConfig);
        }
    }

    /**
     * blank to optional.
     *
     * @param s String value
     * @return Optional<String> result
     */
    private static Optional<String> blankToOptional(String s) {
        if (s == null || s.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(s.trim());
    }
}

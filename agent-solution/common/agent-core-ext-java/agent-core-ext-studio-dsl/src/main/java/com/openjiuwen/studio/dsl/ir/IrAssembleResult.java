/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.openjiuwen.core.workflow.Workflow;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * IR assemble output: workflow plus cross-cutting, model mapping, and node config projections.
 *
 * @param workflow assembled workflow
 * @param crossCutting cross-cutting config
 * @param modelMapping model endpoint mapping
 * @param nodeConfigs per-component redacted configs projection
 * @since 0.1.1
 */
public record IrAssembleResult(
        Workflow workflow,
        IrCrossCuttingConfig crossCutting,
        IrModelMapping modelMapping,
        Map<String, Map<String, Object>> nodeConfigs) {
    /**
     * Creates a new IrAssembleResult instance.
     *
     * @param workflow Workflow value
     * @param crossCutting IrCrossCuttingConfig value
     * @param modelMapping IrModelMapping value
     * @param nodeConfigs per-component configs projection
     */
    public IrAssembleResult {
        if (workflow == null) {
            throw new IrAssembleException("IR_INVALID", "workflow is null");
        }
        if (crossCutting == null) {
            crossCutting = new IrCrossCuttingConfig("", null, null, java.util.Map.of());
        }
        if (modelMapping == null) {
            modelMapping = IrModelMapping.empty();
        }
        nodeConfigs = freezeNodeConfigs(nodeConfigs);
    }

    /**
     * Creates a new IrAssembleResult instance.
     *
     * @param workflow Workflow value
     * @param crossCutting IrCrossCuttingConfig value
     */
    public IrAssembleResult(Workflow workflow, IrCrossCuttingConfig crossCutting) {
        this(workflow, crossCutting, IrModelMapping.empty(), Map.of());
    }

    /**
     * Creates a new IrAssembleResult instance.
     *
     * @param workflow Workflow value
     * @param crossCutting IrCrossCuttingConfig value
     * @param modelMapping IrModelMapping value
     */
    public IrAssembleResult(
            Workflow workflow, IrCrossCuttingConfig crossCutting, IrModelMapping modelMapping) {
        this(workflow, crossCutting, modelMapping, Map.of());
    }

    private static Map<String, Map<String, Object>> freezeNodeConfigs(
            Map<String, Map<String, Object>> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> e : raw.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            out.put(e.getKey(), e.getValue());
        }
        return Collections.unmodifiableMap(out);
    }
}

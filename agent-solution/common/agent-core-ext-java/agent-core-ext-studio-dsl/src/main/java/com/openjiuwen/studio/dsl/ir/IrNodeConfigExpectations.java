/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.flowmessage.FlowMessageConfig;
import com.openjiuwen.studio.dsl.nodes.FlowMessageNode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Builds the <em>expected</em> public configs projection for fidelity checks: IR configs are
 * parsed/normalized the same way node constructors do, then redacted — never compared as a raw
 * IR clone against itself.
 *
 * @since 0.1.1
 */
public final class IrNodeConfigExpectations {
    /**
     * Utility class — no instances.
     */
    private IrNodeConfigExpectations() {
        throw new AssertionError("no IrNodeConfigExpectations instances");
    }

    /**
     * Expected redacted projection for a component type + IR configs.
     *
     * @param nodeType IR type
     * @param irConfigs raw IR configs map
     * @return redacted expectation map
     */
    public static Map<String, Object> expectedProjection(String nodeType, Map<String, Object> irConfigs) {
        return expectedProjection(nodeType, irConfigs, IrNodeDeclarations.none());
    }

    /**
     * Expected redacted projection for a component type + IR configs + node-level declarations.
     *
     * @param nodeType IR type
     * @param irConfigs raw IR configs map
     * @param decl node-level declarations ({@code name} is injected into the configs copy)
     * @return redacted expectation map
     */
    public static Map<String, Object> expectedProjection(
            String nodeType, Map<String, Object> irConfigs, IrNodeDeclarations decl) {
        Map<String, Object> held = new LinkedHashMap<>(heldAfterParse(nodeType, irConfigs));
        (decl == null ? IrNodeDeclarations.none() : decl).injectNameInto(held);
        IrComponentFactory.injectStreamTransformNodeType(nodeType, held);
        return AbstractStudioNode.projectConfigs(held);
    }

    /**
     * Parse/normalize IR configs into the executable view a node would hold.
     *
     * @param nodeType IR type
     * @param irConfigs raw IR configs
     * @return unredacted held view
     */
    static Map<String, Object> heldAfterParse(String nodeType, Map<String, Object> irConfigs) {
        if (FlowMessageNode.IR_TYPE.equals(nodeType) || "jiuwen.message".equals(nodeType)) {
            return FlowMessageConfig.fromNodeConfigs(irConfigs).toExecutableMap();
        }
        return irConfigs == null ? Map.of() : irConfigs;
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import java.util.Map;

/**
 * Node-level IR declarations that live beside {@code configs} in an IR component — Python
 * {@code IRConverter._create_component(node, ...)} reads {@code node.get("name")} /
 * {@code node.get("inputs")} / {@code node.get("outputs")} directly.
 *
 * <p>Java nodes are built from configs alone, so the assembler forwards these declarations to
 * component construction ({@link IrComponentFactory#createSimple}) and to the configs
 * projection used for assembly fidelity.
 *
 * @param name node-level {@code name} (canvas name), nullable
 * @param inputs node-level {@code inputs} declaration, nullable
 * @param outputs node-level {@code outputs} declaration, nullable
 * @since 2026-09-28
 */
public record IrNodeDeclarations(Object name, Object inputs, Object outputs) {
    private static final IrNodeDeclarations NONE = new IrNodeDeclarations(null, null, null);

    /**
     * No declarations — direct component construction outside IR assembly.
     *
     * @return empty declarations
     */
    public static IrNodeDeclarations none() {
        return NONE;
    }

    /**
     * Read the node-level declarations of an IR component.
     *
     * @param node IR component map (nullable)
     * @return declarations (never null)
     */
    public static IrNodeDeclarations of(Map<String, Object> node) {
        if (node == null) {
            return NONE;
        }
        return new IrNodeDeclarations(node.get("name"), node.get("inputs"), node.get("outputs"));
    }

    /**
     * Python {@code IRConverter._create_component}: {@code if "name" not in configs and node_name:
     * configs["name"] = node_name} — inject the canvas name into a mutable configs copy.
     *
     * @param mutableConfigs configs copy handed to the component (mutated in place)
     */
    public void injectNameInto(Map<String, Object> mutableConfigs) {
        if (mutableConfigs == null || mutableConfigs.containsKey("name")) {
            return;
        }
        // Python truthiness: empty string / None are not injected.
        String nodeName = name == null ? "" : String.valueOf(name);
        if (!nodeName.isEmpty()) {
            mutableConfigs.put("name", name);
        }
    }
}

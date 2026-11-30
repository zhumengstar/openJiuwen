/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.openjiuwen.studio.dsl.python.SubprocessPythonCodeExecutor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * FEAT-031 IR checks before assembly — aligned with Python {@code IRConverter.validate_ir_version}
 * and loose build tolerances in {@code ir_converter.build_workflow} / {@code utils.Json2BpmnXmlParser}.
 *
 * <p>L1#27 / oracle:
 * <ul>
 *   <li>Require {@code workflowVersion} (env {@code EXECUTION_SUPPORTED_IR_VERSIONS}, default
 *       {@code ["0.6.0"]}); do not validate {@code schemaVersion}
 *   <li>Tolerate single-component debug IR (no start / empty connections)
 *   <li>Duplicate component ids: later entry wins (dict overwrite); not rejected here
 *   <li>Unknown connection endpoints: ignored at wire time; not rejected here
 * </ul>
 *
 * @since 0.1.1
 */
public final class IrSchemaValidator {
    /** Python {@code EXECUTION_SUPPORTED_IR_VERSIONS_KEY}. */
    public static final String SUPPORTED_IR_VERSIONS_ENV = "EXECUTION_SUPPORTED_IR_VERSIONS";

    /** Python {@code DEFAULT_SUPPORTED_IR_VERSIONS}. */
    public static final String DEFAULT_SUPPORTED_IR_VERSIONS_JSON = "[\"0.6.0\"]";

    private IrSchemaValidator() {
        throw new AssertionError("no IrSchemaValidator instances");
    }

    /**
     * validate.
     *
     * @param irData IR map
     */
    public static void validate(Map<String, Object> irData) {
        if (irData == null) {
            throw new IrAssembleException("IR_REQUIRED_FIELD", "ir_data is required");
        }
        validateWorkflowVersion(irData);

        Object componentsObj = irData.get("components");
        if (componentsObj == null) {
            throw new IrAssembleException("IR_REQUIRED_FIELD", "components is required");
        }
        if (!(componentsObj instanceof List<?> components)) {
            throw new IrAssembleException("IR_TYPE_MISMATCH", "components must be an array");
        }
        if (components.isEmpty()) {
            // Python build_workflow: raise ValueError("ir_data.components is empty")
            throw new IrAssembleException("IR_REQUIRED_FIELD", "components must not be empty");
        }

        // Python: connections = _normalize_list(ir_data.get("connections") or [])
        Object connectionsObj = irData.get("connections");
        if (connectionsObj != null && !(connectionsObj instanceof List<?>)) {
            throw new IrAssembleException("IR_TYPE_MISMATCH", "connections must be an array");
        }

        validateComponentsLoose(components);
    }

    /**
     * Workflow version check — Python {@code IRConverter.validate_ir_version} for Workflow.
     *
     * @param irData IR map
     */
    private static void validateWorkflowVersion(Map<String, Object> irData) {
        if (!irData.containsKey("workflowVersion")) {
            throw new IrAssembleException(
                    "IR_REQUIRED_FIELD", "IR missing field - workflowVersion");
        }
        // Python: ir_version = agentVersion or workflowVersion
        Object agentVersion = irData.get("agentVersion");
        Object workflowVersion = irData.get("workflowVersion");
        String irVersion = firstNonBlank(agentVersion, workflowVersion);
        List<String> supported = loadSupportedIrVersions();
        if (!supported.contains(irVersion)) {
            throw new IrAssembleException(
                    "IR_VERSION_NOT_SUPPORTED",
                    "IR version not supported: '"
                            + irVersion
                            + "'; supported="
                            + supported);
        }
    }

    private static String firstNonBlank(Object a, Object b) {
        // Python: a or b or ""
        if (a != null) {
            String s = String.valueOf(a);
            if (!s.isEmpty()) {
                return s;
            }
        }
        if (b != null) {
            return String.valueOf(b);
        }
        return "";
    }

    /**
     * Load supported IR versions from env (Python {@code os.environ.get}).
     *
     * @return supported version strings
     */
    static List<String> loadSupportedIrVersions() {
        String raw = System.getenv(SUPPORTED_IR_VERSIONS_ENV);
        if (raw == null || raw.isBlank()) {
            raw = DEFAULT_SUPPORTED_IR_VERSIONS_JSON;
        }
        try {
            Object parsed = SubprocessPythonCodeExecutor.SimpleJson.parse(raw.trim());
            if (!(parsed instanceof List<?> list)) {
                throw new IrAssembleException(
                        "IR_VERSION_INCORRECTLY_CONFIGURED",
                        "EXECUTION_SUPPORTED_IR_VERSIONS is incorrectly configured");
            }
            List<String> out = new ArrayList<>();
            for (Object item : list) {
                if (item != null) {
                    out.add(String.valueOf(item));
                }
            }
            return out;
        } catch (IOException e) {
            throw new IrAssembleException(
                    "IR_VERSION_INCORRECTLY_CONFIGURED",
                    "EXECUTION_SUPPORTED_IR_VERSIONS is incorrectly configured");
        }
    }

    /**
     * Component presence / type checks only — no start required, no duplicate rejection.
     *
     * @param components IR components
     */
    @SuppressWarnings("unchecked")
    private static void validateComponentsLoose(List<?> components) {
        int index = 0;
        for (Object raw : components) {
            if (!(raw instanceof Map<?, ?> nodeRaw)) {
                throw new IrAssembleException(
                        "IR_TYPE_MISMATCH", "components[" + index + "] must be an object");
            }
            Map<String, Object> node = (Map<String, Object>) nodeRaw;
            Object idObj = node.get("id");
            Object typeObj = node.get("type");
            if (idObj == null || String.valueOf(idObj).isBlank()) {
                throw new IrAssembleException(
                        "IR_REQUIRED_FIELD", "components[" + index + "].id is required");
            }
            if (!(idObj instanceof String) && !(idObj instanceof Number)) {
                throw new IrAssembleException(
                        "IR_TYPE_MISMATCH", "components[" + index + "].id must be a string");
            }
            if (typeObj == null || String.valueOf(typeObj).isBlank()) {
                throw new IrAssembleException(
                        "IR_REQUIRED_FIELD",
                        "components[" + index + "].type is required (id=" + idObj + ")");
            }
            if (!(typeObj instanceof String)) {
                throw new IrAssembleException(
                        "IR_TYPE_MISMATCH",
                        "components[" + index + "].type must be a string (id=" + idObj + ")");
            }
            String type = String.valueOf(typeObj).trim();
            if (!IrComponentFactory.isSupportedType(type)) {
                throw new IrAssembleException(
                        "IR_COMPONENT_UNKNOWN",
                        "unsupported workflow component type for openjiuwen workflow: " + type);
            }
            Object configs = node.get("configs");
            if (configs != null && !(configs instanceof Map<?, ?>)) {
                throw new IrAssembleException(
                        "IR_TYPE_MISMATCH",
                        "components["
                                + index
                                + "].configs must be an object when present (id="
                                + idObj
                                + ")");
            }
            index++;
        }
    }
}

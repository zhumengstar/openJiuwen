/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.config;

import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Workflow configuration of a controller agent, mirroring the Python
 * {@code jiuwen/controller/common/config.py:WorkflowConfig} dataclass.
 *
 * <p>{@code workflow_ir} is the raw workflow IR map (Python holds it as a dict); the Java port
 * keeps the IR as a {@code Map} as well — IR JSON loading / node assembly happen at the host
 * wiring layer ({@code WorkflowGraphControllerWorkflowExecutor}).</p>
 *
 * @since 0.1.1
 */
public class WorkflowConfig {
    private Map<String, Object> workflowIr = new LinkedHashMap<>();

    // Python default (config.py WorkflowConfig) is WAITING_USER_INPUT
    private ActionAfterCompletionType actionAfterCompletion =
            ActionAfterCompletionType.WAITING_USER_INPUT;
    private String configName;
    private String configDescription;
    private String intentName;
    private String intentDescription;
    private List<Object> arguments = new ArrayList<>();
    private Map<String, Object> inputParameters = new LinkedHashMap<>();

    /**
     * workflowIr.
     *
     * @return workflow IR map
     * @since 0.1.1
     */
    public Map<String, Object> getWorkflowIr() {
        return workflowIr;
    }

    /**
     * Sets workflowIr.
     *
     * @param workflowIr workflow IR map
     * @since 0.1.1
     */
    public void setWorkflowIr(Map<String, Object> workflowIr) {
        this.workflowIr = workflowIr == null ? new LinkedHashMap<>() : workflowIr;
    }

    /**
     * actionAfterCompletion.
     *
     * @return action after completion, may be null
     * @since 0.1.1
     */
    public ActionAfterCompletionType getActionAfterCompletion() {
        return actionAfterCompletion;
    }

    /**
     * Sets actionAfterCompletion.
     *
     * @param actionAfterCompletion action after completion, may be null
     * @since 0.1.1
     */
    public void setActionAfterCompletion(ActionAfterCompletionType actionAfterCompletion) {
        this.actionAfterCompletion = actionAfterCompletion;
    }

    /**
     * configName.
     *
     * @return config name
     * @since 0.1.1
     */
    public String getConfigName() {
        return configName;
    }

    /**
     * Sets configName.
     *
     * @param configName config name
     * @since 0.1.1
     */
    public void setConfigName(String configName) {
        this.configName = configName;
    }

    /**
     * configDescription.
     *
     * @return config description
     * @since 0.1.1
     */
    public String getConfigDescription() {
        return configDescription;
    }

    /**
     * Sets configDescription.
     *
     * @param configDescription config description
     * @since 0.1.1
     */
    public void setConfigDescription(String configDescription) {
        this.configDescription = configDescription;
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
     * arguments.
     *
     * @return workflow arguments
     * @since 0.1.1
     */
    public List<Object> getArguments() {
        return arguments;
    }

    /**
     * Sets arguments.
     *
     * @param arguments workflow arguments
     * @since 0.1.1
     */
    public void setArguments(List<Object> arguments) {
        this.arguments = arguments == null ? new ArrayList<>() : arguments;
    }

    /**
     * inputParameters.
     *
     * @return input parameter map
     * @since 0.1.1
     */
    public Map<String, Object> getInputParameters() {
        return inputParameters;
    }

    /**
     * Sets inputParameters.
     *
     * @param inputParameters input parameter map
     * @since 0.1.1
     */
    public void setInputParameters(Map<String, Object> inputParameters) {
        this.inputParameters = inputParameters == null ? new LinkedHashMap<>() : inputParameters;
    }
}

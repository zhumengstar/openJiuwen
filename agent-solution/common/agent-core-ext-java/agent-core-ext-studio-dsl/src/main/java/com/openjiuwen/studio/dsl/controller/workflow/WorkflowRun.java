/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.workflow;

import java.util.Iterator;
import java.util.Map;

/**
 * One run of a workflow execution, produced by {@link ControllerWorkflowExecutor}.
 *
 * <p>{@link #astream} yields stream frames ({@code StreamData} carriers — the §3 engine emits
 * maps, host executors may emit {@code StreamData}); {@link #getWorkflowState} /
 * {@link #getExecuteStatus} / {@link #getRuntimeContext} expose the run's checkpoint surface
 * (Python {@code workflow_instance.get_state() / execute_status / runtime_context});</p>
 *
 * <p>{@link #cleanup} mirrors the Python {@code _cleanup_workflow_instance}: interrupted runs
 * must preserve the checkpoint state for the next resume round, finished/failed runs clear it.</p>
 *
 * @since 0.1.1
 */
public interface WorkflowRun {
    /**
     * Python {@code workflow_instance.astream(**workflow_input)} parity.
     *
     * @param workflowInput workflow input map ({@code query}, {@code workflow_req_params},
     *        {@code inputs}, ...)
     * @return stream frame iterator
     * @since 0.1.1
     */
    Iterator<Object> astream(Map<String, Object> workflowInput);

    /**
     * Python {@code get_workflow_state} parity — the workflow checkpoint for interrupt/resume.
     *
     * @return checkpoint, may be null
     * @since 0.1.1
     */
    Object getWorkflowState();

    /**
     * Python {@code get_execute_status} parity.
     *
     * @return execute status string
     * @since 0.1.1
     */
    String getExecuteStatus();

    /**
     * Python {@code get_runtime_context} parity.
     *
     * @return runtime context map
     * @since 0.1.1
     */
    Map<String, Object> getRuntimeContext();

    /**
     * Python {@code _cleanup_workflow_instance} parity.
     *
     * @param preserveState whether to keep the checkpoint (interrupted runs)
     * @since 0.1.1
     */
    void cleanup(boolean preserveState);
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.contract;

import com.openjiuwen.studio.dsl.adapter.control.StudioSubWorkflowAssembler;

import java.util.Map;

/**
 * Resolves nested workflow refs (provided by FEAT-027 impl or tests).
 *
 * <p>Host returns an already-assembled child ({@code Flow*Node} instances wired into core
 * {@link com.openjiuwen.core.workflow.Workflow}).
 *
 * @since 2026-08-17
 */

@FunctionalInterface
public interface SubWorkflowResolver {
    /**
     * resolve.
     *
     * @param configs configs
     * @return assembled child workflow
     */
    StudioSubWorkflowAssembler.AssembledSub resolve(Map<String, Object> configs);
}

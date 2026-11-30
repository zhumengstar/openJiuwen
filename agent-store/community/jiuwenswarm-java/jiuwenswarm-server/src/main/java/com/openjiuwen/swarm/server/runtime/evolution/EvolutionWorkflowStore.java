/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.evolution;

import java.util.List;
import java.util.Optional;

/** Durable optimistic-locking store for evolution workflow state. */
public interface EvolutionWorkflowStore {
    /** Return a workflow by id. */
    Optional<EvolutionWorkflow> get(String sessionId, String workflowId);

    /** Find an idempotent proposal by its one-way request-token hash. */
    Optional<EvolutionWorkflow> findByTokenHash(String sessionId, String requestTokenHash);

    /** List workflows for one session in deterministic creation order. */
    List<EvolutionWorkflow> list(String sessionId);

    /** Insert a new workflow, or return the existing idempotent workflow. */
    EvolutionWorkflow create(EvolutionWorkflow workflow);

    /** Replace a workflow only when its current revision matches. */
    EvolutionWorkflow update(EvolutionWorkflow workflow, long expectedRevision);
}

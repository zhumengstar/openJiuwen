/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.evolution;

import com.openjiuwen.swarm.common.SensitiveDataFilter;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Durable proposal, approval, apply, and recovery boundary for Skill evolution.
 *
 * <p>The request token is one-way hashed before reaching persistent state. Applying is
 * delegated to an idempotent {@link EvolutionApplier}; the workflow id is its operation
 * key, so an {@code APPLYING} record left by a process crash can be safely resumed.</p>
 */
public final class EvolutionWorkflowService {
    private static final Set<String> ACTIONS = Set.of(
            "evolve", "evolve_simplify", "evolve_rebuild", "evolve_rollback");

    private final EvolutionWorkflowStore store;
    private final EvolutionApplier applier;
    private final Clock clock;

    public EvolutionWorkflowService(EvolutionWorkflowStore store, EvolutionApplier applier) {
        this(store, applier, Clock.systemUTC());
    }

    public EvolutionWorkflowService(EvolutionWorkflowStore store, EvolutionApplier applier, Clock clock) {
        if (store == null || applier == null || clock == null) {
            throw new IllegalArgumentException("store, applier, and clock are required");
        }
        this.store = store;
        this.applier = applier;
        this.clock = clock;
    }

    /** Create or recover the proposal associated with one idempotency token. */
    public EvolutionWorkflow propose(String sessionId, String skillName, String action,
                                     String userIntent, String requestToken,
                                     Map<String, Object> proposal) {
        String normalizedAction = required(action, "action");
        if (!ACTIONS.contains(normalizedAction)) {
            throw failure("EVOLUTION_ACTION_NOT_SUPPORTED", "Unsupported evolution action: " + normalizedAction);
        }
        String tokenHash = hash(required(requestToken, "requestToken"));
        EvolutionWorkflow existing = store.findByTokenHash(required(sessionId, "sessionId"), tokenHash)
                .orElse(null);
        if (existing != null) {
            return existing;
        }
        Instant now = clock.instant();
        String id = "evo-" + tokenHash.substring(0, 24);
        EvolutionWorkflow workflow = new EvolutionWorkflow(id, sessionId, required(skillName, "skillName"),
                normalizedAction, userIntent, EvolutionWorkflowState.PROPOSED, 0, tokenHash,
                proposal, Map.of(), "", now, now);
        return store.create(workflow);
    }

    public List<EvolutionWorkflow> list(String sessionId) {
        return store.list(required(sessionId, "sessionId"));
    }

    /** Approve a proposal. Repeating the same approval is harmless. */
    public EvolutionWorkflow approve(String sessionId, String workflowId) {
        EvolutionWorkflow current = requiredWorkflow(sessionId, workflowId);
        return switch (current.state()) {
            case PROPOSED -> transition(current, EvolutionWorkflowState.APPROVED, current.result(), "");
            case APPROVED, APPLYING, APPLIED -> current;
            case REJECTED -> throw failure("EVOLUTION_ALREADY_REJECTED", "Evolution proposal was rejected");
            case FAILED -> throw failure("EVOLUTION_RESUME_REQUIRED", "Failed evolution must be resumed explicitly");
        };
    }

    /** Reject a proposal before applying it. Repeating rejection is harmless. */
    public EvolutionWorkflow reject(String sessionId, String workflowId, String reason) {
        EvolutionWorkflow current = requiredWorkflow(sessionId, workflowId);
        return switch (current.state()) {
            case PROPOSED, APPROVED -> transition(current, EvolutionWorkflowState.REJECTED,
                    current.result(), sanitize(reason));
            case REJECTED -> current;
            case APPLYING, APPLIED -> throw failure("EVOLUTION_ALREADY_APPLYING",
                    "Evolution can no longer be rejected");
            case FAILED -> throw failure("EVOLUTION_RESUME_REQUIRED", "Failed evolution must be resumed explicitly");
        };
    }

    /** Apply an approved proposal. Repeating a completed apply returns the stored result. */
    public EvolutionWorkflow apply(String sessionId, String workflowId) {
        EvolutionWorkflow current = requiredWorkflow(sessionId, workflowId);
        if (current.state() == EvolutionWorkflowState.APPLIED) {
            return current;
        }
        if (current.state() != EvolutionWorkflowState.APPROVED
                && current.state() != EvolutionWorkflowState.APPLYING
                && current.state() != EvolutionWorkflowState.FAILED) {
            throw failure("EVOLUTION_NOT_APPROVED", "Evolution proposal must be approved before apply");
        }
        EvolutionWorkflow applying = current.state() == EvolutionWorkflowState.APPLYING
                ? current : transition(current, EvolutionWorkflowState.APPLYING, current.result(), "");
        EvolutionApplier.ApplyReceipt receipt = null;
        try {
            receipt = applier.apply(applying);
            EvolutionWorkflow applied = applying.transition(EvolutionWorkflowState.APPLIED,
                    receipt == null ? Map.of() : receipt.result(), "", clock.instant());
            return store.update(applied, applying.revision());
        } catch (Exception error) {
            rollback(applying, receipt, error);
            EvolutionWorkflow latest = store.get(sessionId, workflowId).orElse(applying);
            if (latest.state() == EvolutionWorkflowState.APPLIED) {
                return latest;
            }
            EvolutionWorkflow failed = latest.transition(EvolutionWorkflowState.FAILED,
                    latest.result(), sanitize(error.getMessage()), clock.instant());
            try {
                store.update(failed, latest.revision());
            } catch (RuntimeException persistenceError) {
                error.addSuppressed(persistenceError);
            }
            String code = error instanceof EvolutionWorkflowException workflowError
                    ? workflowError.code() : "EVOLUTION_APPLY_FAILED";
            throw new EvolutionWorkflowException(code,
                    "Evolution apply failed: " + sanitize(error.getMessage()), error);
        }
    }

    /** Resume a crash-left APPLYING or explicitly FAILED operation. */
    public EvolutionWorkflow resume(String sessionId, String workflowId) {
        EvolutionWorkflow current = requiredWorkflow(sessionId, workflowId);
        if (current.state() == EvolutionWorkflowState.APPLIED) {
            return current;
        }
        if (current.state() != EvolutionWorkflowState.APPLYING
                && current.state() != EvolutionWorkflowState.FAILED) {
            throw failure("EVOLUTION_NOT_RESUMABLE", "Evolution workflow is not resumable");
        }
        return apply(sessionId, workflowId);
    }

    private EvolutionWorkflow requiredWorkflow(String sessionId, String workflowId) {
        return store.get(required(sessionId, "sessionId"), required(workflowId, "workflowId"))
                .orElseThrow(() -> failure("EVOLUTION_NOT_FOUND", "Evolution workflow not found"));
    }

    private EvolutionWorkflow transition(EvolutionWorkflow current, EvolutionWorkflowState next,
                                         Map<String, Object> result, String error) {
        EvolutionWorkflow changed = current.transition(next, result, error, clock.instant());
        try {
            return store.update(changed, current.revision());
        } catch (IllegalStateException conflict) {
            EvolutionWorkflow latest = requiredWorkflow(current.sessionId(), current.id());
            if (latest.state() == next) {
                return latest;
            }
            throw new EvolutionWorkflowException("EVOLUTION_REVISION_CONFLICT",
                    "Evolution workflow changed concurrently", conflict);
        }
    }

    private void rollback(EvolutionWorkflow workflow, EvolutionApplier.ApplyReceipt receipt, Exception original) {
        try {
            applier.rollback(workflow, receipt);
        } catch (Exception rollbackError) {
            original.addSuppressed(rollbackError);
        }
    }

    private static EvolutionWorkflowException failure(String code, String message) {
        return new EvolutionWorkflowException(code, message);
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) {
            throw failure("INVALID_ARGUMENT", field + " is required");
        }
        return value.strip();
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static String sanitize(String value) {
        return value == null ? "" : SensitiveDataFilter.sanitize(value);
    }
}

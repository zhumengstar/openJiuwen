/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.evolution;

import java.util.Map;
import java.util.Collections;
import java.util.LinkedHashMap;

/** Transaction boundary used to apply and roll back an approved evolution. */
public interface EvolutionApplier {
    /** Apply an operation idempotently using {@link EvolutionWorkflow#id()} as its operation key. */
    ApplyReceipt apply(EvolutionWorkflow workflow) throws Exception;

    /** Roll back a partially applied operation. Implementations must tolerate repeated calls. */
    void rollback(EvolutionWorkflow workflow, ApplyReceipt receipt) throws Exception;

    /** Default deployment boundary when the Phase 5 Skill mutation backend is absent. */
    static EvolutionApplier unavailable() {
        return new EvolutionApplier() {
            @Override
            public ApplyReceipt apply(EvolutionWorkflow workflow) {
                throw new EvolutionWorkflowException("EVOLUTION_APPLIER_UNAVAILABLE",
                        "Skill evolution apply backend is not configured");
            }

            @Override
            public void rollback(EvolutionWorkflow workflow, ApplyReceipt receipt) {
                // No mutation occurred.
            }
        };
    }

    /** Non-sensitive apply result plus rollback state retained only by the active call. */
    record ApplyReceipt(Map<String, Object> result, Object rollbackState) {
        public ApplyReceipt {
            result = result == null ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(result));
        }
    }
}

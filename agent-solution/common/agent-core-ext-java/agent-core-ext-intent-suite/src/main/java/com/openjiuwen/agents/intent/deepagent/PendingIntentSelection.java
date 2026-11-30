/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.deepagent;

import com.openjiuwen.agents.intent.model.A2ADelegateArguments;
import com.openjiuwen.agents.intent.model.IntentDefinition;
import com.openjiuwen.agents.intent.result.A2ADelegateIntentResultFunction;

import java.util.List;
import java.util.Objects;

/** Immutable checkpoint data; contains no executable functions or live runtime objects. */
record PendingIntentSelection(String originalToolCallId, String executionToolCallId, String semantic,
        List<Candidate> candidates, Phase phase, String confirmationId) {
    enum Phase {
        WAITING_USER,
        WAITING_MODEL,
        SELECTED,
        HANDED_OFF
    }

    PendingIntentSelection {
        Objects.requireNonNull(originalToolCallId, "originalToolCallId");
        Objects.requireNonNull(executionToolCallId, "executionToolCallId");
        Objects.requireNonNull(semantic, "semantic");
        Objects.requireNonNull(phase, "phase");
        Objects.requireNonNull(confirmationId, "confirmationId");
        candidates = List.copyOf(candidates);
    }

    PendingIntentSelection withConfirmation(String id) {
        return new PendingIntentSelection(originalToolCallId, executionToolCallId, semantic, candidates, phase, id);
    }

    PendingIntentSelection selected(String callId) {
        return new PendingIntentSelection(originalToolCallId, callId, semantic, candidates, Phase.SELECTED,
                confirmationId);
    }

    PendingIntentSelection waitingForUser(String callId) {
        return new PendingIntentSelection(originalToolCallId, callId, semantic, candidates, Phase.WAITING_USER,
                confirmationId);
    }

    PendingIntentSelection handedOff() {
        return new PendingIntentSelection(originalToolCallId, executionToolCallId, semantic, candidates,
                Phase.HANDED_OFF, confirmationId);
    }

    record Candidate(String id, String description, String remoteAgentId) {
        static Candidate from(IntentDefinition intent) {
            if (!(intent.resultArguments() instanceof A2ADelegateArguments arguments)) {
                throw new IllegalArgumentException("intent candidate requires A2A delegate arguments");
            }
            return new Candidate(intent.id(), intent.description(), arguments.remoteAgentId());
        }

        IntentDefinition definition() {
            return new IntentDefinition(id, description, new A2ADelegateIntentResultFunction(),
                    new A2ADelegateArguments(remoteAgentId));
        }
    }
}

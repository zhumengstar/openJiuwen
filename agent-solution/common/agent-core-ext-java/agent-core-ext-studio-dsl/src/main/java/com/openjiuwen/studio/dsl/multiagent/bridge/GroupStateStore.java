/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.bridge;

import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;

/**
 * Conversation-scoped {@link AgentGroupState} store SPI for resuming hosts.
 *
 * <p>A {@link com.openjiuwen.studio.dsl.multiagent.HierarchicalAgentGroup} stops itself once a request's
 * stream is drained (finally
 * parity), so a server host must restart it per request — fresh, or from the paused state saved
 * under the conversation id. Implementations decide where the state lives (in-memory map,
 * persisted {@code AgentGroupState.toDict()} snapshot, ...); hosts wire the store into
 * {@link ResumingGroupHandlerAdapter}.</p>
 *
 * <p>{@code conversationId} may be null (plain unit usage without a session) — implementations
 * should tolerate it (treat as no-op).</p>
 *
 * @since 0.1.1
 */
public interface GroupStateStore {
    /**
     * Save the group state of a paused run for later resume.
     *
     * @param conversationId conversation id (group session id), may be null
     * @param state the group state captured after the interrupt
     * @since 0.1.1
     */
    void save(String conversationId, AgentGroupState state);

    /**
     * Take (and remove) the saved state of a conversation.
     *
     * @param conversationId conversation id, may be null
     * @return the saved state, or null when nothing was paused for this conversation
     * @since 0.1.1
     */
    AgentGroupState take(String conversationId);

    /**
     * Drop the saved state of a finished conversation.
     *
     * @param conversationId conversation id, may be null
     * @since 0.1.1
     */
    void remove(String conversationId);
}

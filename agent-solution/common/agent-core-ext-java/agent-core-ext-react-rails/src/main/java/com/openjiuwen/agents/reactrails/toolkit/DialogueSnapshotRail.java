/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Keeps the latest user / assistant dialogue of each session for tools that fork it.
 *
 * <p>A tool body does not see the conversation it was called from. Before every model call this rail
 * copies the text turns of the request (system prompts, tool calls and tool results dropped) keyed by
 * session id; a forking tool (for example a skill run in fork mode) reads {@link #latest(String)} to hand
 * the parent dialogue to its sub-agent. Bounded: the most recent {@value #MAX_MESSAGES} turns of the most
 * recently active {@value #MAX_SESSIONS} sessions.</p>
 *
 * @since 0.1.3
 */
public class DialogueSnapshotRail extends AgentRail {
    /** Callback priority (higher runs first): last, after rails that edit the request. */
    public static final int PRIORITY = 0;

    static final int MAX_MESSAGES = 40;

    static final int MAX_SESSIONS = 256;

    private static final Map<String, List<BaseMessage>> SNAPSHOTS = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(final Map.Entry<String, List<BaseMessage>> eldest) {
                    return size() > MAX_SESSIONS;
                }
            });

    /**
     * Creates the rail.
     */
    public DialogueSnapshotRail() {
        setPriority(PRIORITY);
    }

    /**
     * Latest dialogue of a session.
     *
     * @param sessionId session id
     * @return text turns, oldest first (empty when none recorded)
     */
    public static List<BaseMessage> latest(final String sessionId) {
        List<BaseMessage> snapshot = sessionId == null ? null : SNAPSHOTS.get(sessionId);
        return snapshot == null ? List.of() : snapshot;
    }

    /**
     * Before a model call: record the request's text turns.
     *
     * @param ctx callback context
     */
    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        AgentSessionApi session = ctx.getSession();
        if (session == null || session.getSessionId() == null
                || !(ctx.getInputs() instanceof ModelCallInputs inputs) || inputs.getMessages() == null) {
            return;
        }
        List<BaseMessage> turns = new ArrayList<>();
        for (Object item : inputs.getMessages()) {
            if (!(item instanceof BaseMessage message)
                    || !"user".equals(message.getRole()) && !"assistant".equals(message.getRole())) {
                continue;
            }
            String role = message.getRole();
            String text = message.getContentAsString();
            if (text != null && !text.isBlank()) {
                turns.add(new BaseMessage(role, text));
            }
        }
        List<BaseMessage> kept = turns.subList(Math.max(0, turns.size() - MAX_MESSAGES), turns.size());
        SNAPSHOTS.put(session.getSessionId(), List.copyOf(kept));
    }
}

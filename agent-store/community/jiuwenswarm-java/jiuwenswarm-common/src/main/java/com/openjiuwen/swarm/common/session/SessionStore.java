/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.session;

import java.util.List;
import java.util.Optional;

/**
 * Shared persistent session contract used by Gateway and AgentServer.
 *
 * @since 0.2.5
 */
public interface SessionStore {
    /** Create or recover an idempotent session. */
    SessionCreateResult create(SessionCreateRequest request);

    /** Read one session by its canonical identifier. */
    Optional<SessionMetadata> get(String sessionId);

    /** List sessions by descending activity. */
    SessionPage list(int limit, int offset);

    /** Return every valid session by descending activity. */
    default List<SessionMetadata> listAll() {
        throw new UnsupportedOperationException("listAll is not supported by this session store");
    }

    /** Rename or clear a session title. */
    default Optional<SessionMetadata> rename(String sessionId, String title) {
        throw new UnsupportedOperationException("rename is not supported by this session store");
    }

    /** Pin or unpin a session and compact all pin-order values. */
    default Optional<SessionMetadata> pin(String sessionId, boolean pinned) {
        throw new UnsupportedOperationException("pin is not supported by this session store");
    }

    /** Update the immutable project binding before a session has history. */
    default Optional<SessionMetadata> bindProject(String sessionId, String projectId, String projectDir,
            String workMode) {
        throw new UnsupportedOperationException("bindProject is not supported by this session store");
    }

    /** Persist the canonical model selected for subsequent turns in this session. */
    default Optional<SessionMetadata> bindModel(String sessionId, String model) {
        throw new UnsupportedOperationException("bindModel is not supported by this session store");
    }

    /** Bind or clear the durable team identity associated with a session. */
    default Optional<SessionMetadata> bindTeam(String sessionId, String teamName) {
        throw new UnsupportedOperationException("bindTeam is not supported by this session store");
    }

    /** Bind a durable team identity and its source template to a session. */
    default Optional<SessionMetadata> bindTeam(String sessionId, String teamName, String teamTemplateId) {
        return bindTeam(sessionId, teamName);
    }

    /** Delete a session directory without following symbolic links. */
    default boolean delete(String sessionId) {
        throw new UnsupportedOperationException("delete is not supported by this session store");
    }

    /** Fork a session and copy history through the requested record ID, or all history when absent. */
    default SessionCreateResult fork(String sourceSessionId, String throughRecordId, SessionCreateRequest request) {
        throw new UnsupportedOperationException("fork is not supported by this session store");
    }

    /** Remove the newest complete user turns and return the remaining record count. */
    default int rewind(String sessionId, int turns) {
        throw new UnsupportedOperationException("rewind is not supported by this session store");
    }

    /** Update transient processing metadata. */
    void markProcessing(String sessionId, boolean processing);

    /** Append one durable history event. */
    void appendHistory(String sessionId, HistoryRecord record);

    /** Read a newest-first page of history. */
    HistoryPage historyPage(String sessionId, int pageIndex, int pageSize);

    /** Read the newest records in chronological order. */
    List<HistoryRecord> recentHistory(String sessionId, int limit);

    /** Read all records in chronological order for bounded server-side filtering and export. */
    default List<HistoryRecord> listHistory(String sessionId) {
        throw new UnsupportedOperationException("listHistory is not supported by this session store");
    }

    /** Read the latest context-window usage observed for a session. */
    default Optional<SessionContextUsage> getContextUsage(String sessionId) {
        return Optional.empty();
    }

    /** Persist the latest context-window usage observed for a session. */
    default void saveContextUsage(String sessionId, SessionContextUsage usage) {
        throw new UnsupportedOperationException("context usage is not supported by this session store");
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team.runtime;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Persistence boundary for recoverable team-run ownership and member state. */
public interface TeamRunRepository {
    void save(TeamRunSnapshot snapshot);

    Optional<TeamRunSnapshot> get(String teamId, String sessionId);

    List<TeamRunSnapshot> recoverable();

    record TeamRunSnapshot(int schemaVersion, String sessionId, String tenantId, String teamId,
            String ownerRequestId, String skillRevision, String state, long updatedAtEpochMillis,
            Map<String, MemberSnapshot> members, Map<String, TaskSnapshot> tasks) {
        public TeamRunSnapshot {
            skillRevision = skillRevision == null ? "" : skillRevision;
            members = members == null ? Map.of() : Map.copyOf(members);
            tasks = tasks == null ? Map.of() : Map.copyOf(tasks);
        }

        /** Compatibility constructor for snapshots written before the dynamic task board. */
        public TeamRunSnapshot(int schemaVersion, String sessionId, String tenantId, String teamId,
                String ownerRequestId, String skillRevision, String state, long updatedAtEpochMillis,
                Map<String, MemberSnapshot> members) {
            this(schemaVersion, sessionId, tenantId, teamId, ownerRequestId, skillRevision, state,
                    updatedAtEpochMillis, members, Map.of());
        }

        /** Compatibility constructor for snapshots written before shared-skill revision capture. */
        public TeamRunSnapshot(int schemaVersion, String sessionId, String tenantId, String teamId,
                String ownerRequestId, String state, long updatedAtEpochMillis,
                Map<String, MemberSnapshot> members) {
            this(schemaVersion, sessionId, tenantId, teamId, ownerRequestId, "", state,
                    updatedAtEpochMillis, members, Map.of());
        }
    }

    record MemberSnapshot(String memberId, String transport, String state, String requestId, String streamId,
            long lastSequence, String remoteAgentName, String remoteContextId, String remoteTaskId,
            String terminalErrorCode) {
    }

    /** Durable task-board row carried by a team-run snapshot. */
    record TaskSnapshot(String taskId, String title, String content, String status, String assignee,
            List<String> dependencies, long updatedAtEpochMillis) {
        public TaskSnapshot {
            dependencies = dependencies == null ? List.of() : List.copyOf(dependencies);
        }
    }
}

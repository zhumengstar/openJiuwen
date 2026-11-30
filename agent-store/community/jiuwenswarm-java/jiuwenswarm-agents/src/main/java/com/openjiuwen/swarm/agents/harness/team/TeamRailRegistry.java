/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team;

import com.openjiuwen.swarm.agents.harness.team.TeamRuntimeInheritance.MemberInfo;
import com.openjiuwen.swarm.agents.harness.team.TeamRuntimeInheritance.RuntimeInfo;
import com.openjiuwen.swarm.agents.harness.team.TeamRuntimeInheritance.TeamWorkspaceInfo;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Process-local registry for rails mounted on live team members.
 *
 * <p>Team execution is owned by the server-side {@code TeamRunCoordinator};
 * this registry intentionally contains only the rail state needed by the
 * provider assembly layer. It replaces the former monolithic team manager,
 * whose runner and distributed-runtime branches were not executable.</p>
 */
public final class TeamRailRegistry {

    private static final TeamRailRegistry INSTANCE = new TeamRailRegistry();

    private final Map<String, TeamRailMountContext> leaderContexts = new ConcurrentHashMap<>();
    private final Map<String, List<TeamRailMountContext>> memberContexts = new ConcurrentHashMap<>();
    private final Map<String, List<MountedRail>> liveRails = new ConcurrentHashMap<>();
    private final Map<String, Object> skillRails = new ConcurrentHashMap<>();
    private final Map<String, Object> skillCreateRails = new ConcurrentHashMap<>();
    private final Map<String, List<Object>> memberSkillEvolutionRails = new ConcurrentHashMap<>();
    private final Set<String> deferredEvolutionWatchers = ConcurrentHashMap.newKeySet();

    private TeamRailRegistry() {
    }

    /** Return the shared registry. The channel is part of each mount context. */
    public static TeamRailRegistry getInstance() {
        return INSTANCE;
    }

    /** Build the context required to restore provider-mounted rails. */
    public TeamRailMountContext createMountContext(
            Object agent,
            String role,
            String channel,
            String language,
            String memberName,
            String modelName,
            String rootDir,
            String projectDir,
            String skillsDir,
            String teamId,
            Map<String, Object> config,
            Object trajectorySpanProcessor) {
        Objects.requireNonNull(agent, "agent");
        String resolvedChannel = defaultIfBlank(channel, "default");
        String resolvedLanguage = defaultIfBlank(language, "cn");
        String resolvedMember = defaultIfBlank(memberName, "team_member");
        String resolvedModel = defaultIfBlank(
                modelName,
                TeamRuntimeInheritance.getDefaultModelName(config));

        TeamWorkspaceInfo workspace = new TeamWorkspaceInfo();
        workspace.setRootDir(rootDir);
        workspace.setProjectDir(projectDir);
        workspace.setSkillsDir(skillsDir);
        workspace.setTeamId(teamId == null ? "" : teamId);
        workspace.setConfig(config);
        workspace.setTrajectorySpanProcessor(trajectorySpanProcessor);
        return new TeamRailMountContext(
                agent,
                new MemberInfo(resolvedMember, resolvedModel, role),
                new RuntimeInfo(resolvedChannel, resolvedLanguage),
                workspace);
    }

    public void registerTeamRailContext(String sessionId, TeamRailMountContext context) {
        requireSessionId(sessionId);
        Objects.requireNonNull(context, "context");
        if ("leader".equals(context.memberInfo().getRole())) {
            leaderContexts.putIfAbsent(sessionId, context);
        }
    }

    public void registerTeamMemberRailContext(String sessionId, TeamRailMountContext context) {
        requireSessionId(sessionId);
        Objects.requireNonNull(context, "context");
        List<TeamRailMountContext> contexts = memberContexts.computeIfAbsent(
                sessionId,
                ignored -> new CopyOnWriteArrayList<>());
        if (contexts.stream().noneMatch(existing -> existing.agent() == context.agent())) {
            contexts.add(context);
        }
    }

    public TeamRailMountContext getTeamRailContext(String sessionId) {
        requireSessionId(sessionId);
        return leaderContexts.get(sessionId);
    }

    public void registerTeamLiveRail(String sessionId, Object agent, Object rail) {
        requireSessionId(sessionId);
        MountedRail mounted = new MountedRail(
                Objects.requireNonNull(agent, "agent"),
                Objects.requireNonNull(rail, "rail"));
        List<MountedRail> rails = liveRails.computeIfAbsent(
                sessionId,
                ignored -> new CopyOnWriteArrayList<>());
        if (!rails.contains(mounted)) {
            rails.add(mounted);
        }
    }

    public void registerTeamSkillRail(String sessionId, Object rail) {
        skillRails.put(requireSessionId(sessionId), Objects.requireNonNull(rail, "rail"));
    }

    public void registerTeamSkillCreateRail(String sessionId, Object rail) {
        skillCreateRails.put(requireSessionId(sessionId), Objects.requireNonNull(rail, "rail"));
    }

    public void registerTeamMemberSkillEvolutionRail(String sessionId, Object rail) {
        requireSessionId(sessionId);
        Objects.requireNonNull(rail, "rail");
        List<Object> rails = memberSkillEvolutionRails.computeIfAbsent(
                sessionId,
                ignored -> new CopyOnWriteArrayList<>());
        if (!rails.contains(rail)) {
            rails.add(rail);
        }
    }

    public void markTeamEvolutionWatcherDeferred(String sessionId) {
        deferredEvolutionWatchers.add(requireSessionId(sessionId));
    }

    public boolean consumeTeamEvolutionWatcherDeferred(String sessionId) {
        return deferredEvolutionWatchers.remove(requireSessionId(sessionId));
    }

    /** Remove every rail reference owned by a completed session. */
    public void clearSession(String sessionId) {
        requireSessionId(sessionId);
        leaderContexts.remove(sessionId);
        memberContexts.remove(sessionId);
        liveRails.remove(sessionId);
        skillRails.remove(sessionId);
        skillCreateRails.remove(sessionId);
        memberSkillEvolutionRails.remove(sessionId);
        deferredEvolutionWatchers.remove(sessionId);
    }

    private static String requireSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId must not be blank");
        }
        return sessionId;
    }

    private static String defaultIfBlank(String value, String defaultValue) {
        return value == null || value.isBlank() ? defaultValue : value;
    }

    /** State needed to reconstruct a rail for a live team member. */
    public record TeamRailMountContext(
            Object agent,
            MemberInfo memberInfo,
            RuntimeInfo runtime,
            TeamWorkspaceInfo teamWorkspace) {
        public TeamRailMountContext {
            Objects.requireNonNull(agent, "agent");
            Objects.requireNonNull(memberInfo, "memberInfo");
            Objects.requireNonNull(runtime, "runtime");
            Objects.requireNonNull(teamWorkspace, "teamWorkspace");
        }
    }

    private record MountedRail(Object agent, Object rail) {
        @Override
        public boolean equals(Object candidate) {
            return candidate instanceof MountedRail other
                    && agent == other.agent
                    && rail == other.rail;
        }

        @Override
        public int hashCode() {
            return 31 * System.identityHashCode(agent) + System.identityHashCode(rail);
        }
    }
}

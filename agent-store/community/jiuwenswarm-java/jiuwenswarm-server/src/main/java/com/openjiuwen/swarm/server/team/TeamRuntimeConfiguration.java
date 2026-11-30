/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCardResolver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunCoordinator;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.session.SessionStore;
import com.openjiuwen.swarm.server.runtime.skill.SkillManager;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Process-owned composition for durable team lifecycle and agent-runtime A2A transport. */
@Configuration
public class TeamRuntimeConfiguration {
    @Bean
    TeamBindingStore teamBindingStore() {
        return new TeamBindingStore(Paths.getUserWorkspaceDir().resolve(".agent_teams"));
    }

    @Bean
    TeamEntityStore teamEntityStore() {
        return new TeamEntityStore(Paths.getUserWorkspaceDir().resolve(".agent_teams"));
    }

    @Bean
    TeamRunRepository teamRunRepository() {
        return new FileTeamRunRepository(Paths.getUserWorkspaceDir().resolve(".agent_teams"));
    }

    @Bean(destroyMethod = "close")
    TeamRunCoordinator teamRunCoordinator(TeamRunRepository repository) {
        TeamRunCoordinator coordinator = new TeamRunCoordinator(repository);
        coordinator.recoverAbandonedRuns();
        return coordinator;
    }

    @Bean(destroyMethod = "close")
    CoreTeamToolsAdapter coreTeamToolsAdapter() {
        return new CoreTeamToolsAdapter();
    }

    @Bean(destroyMethod = "close")
    ScopedTeamToolRuntime scopedTeamToolRuntime(TeamRunCoordinator runs, TeamEntityStore entities,
            CoreTeamToolsAdapter coreTools) {
        return new ScopedTeamToolRuntime(runs, entities, coreTools);
    }

    @Bean
    TeamControlService teamControlService(TeamBindingStore bindings, TeamEntityStore entities,
            SessionStore sessions, TeamRunCoordinator runs) {
        return new TeamControlService(bindings, entities, sessions, runs);
    }

    @Bean
    TeamExecutionPlanner teamExecutionPlanner() {
        return new RosterTeamExecutionPlanner();
    }

    @Bean(destroyMethod = "close")
    TeamConversationService teamConversationService(TeamEntityStore entities, TeamRunCoordinator runs,
            SessionStore sessions, SkillManager skills, AgentRuntimeLocalMemberTransport local,
            AgentRuntimeA2aMemberTransport remote, TeamExecutionPlanner planner,
            ScopedTeamToolRuntime teamTools) {
        return new TeamConversationService(entities, runs, sessions, skills, local, remote, planner, teamTools);
    }

    @Bean
    TeamHistoryService teamHistoryService(SessionStore sessions, TeamEntityStore entities,
            TeamRunCoordinator runs, TeamConversationService conversations) {
        return new TeamHistoryService(sessions, entities, runs, conversations);
    }

    @Bean
    AgentRuntimeA2aMemberTransport agentRuntimeA2aMemberTransport(RemoteAgentCaller caller,
            A2ARemoteAgentCardRegistry registry, RemoteMemberLifecycleManager lifecycle) {
        return new AgentRuntimeA2aMemberTransport(caller, registry, lifecycle);
    }

    @Bean(destroyMethod = "close")
    RemoteMemberLifecycleManager remoteMemberLifecycleManager(A2ARemoteAgentCardRegistry registry,
            ObjectProvider<RemoteAgentCardResolver> resolverProvider) {
        RemoteAgentCardResolver resolver = resolverProvider.getIfAvailable();
        RemoteMemberLifecycleManager.HealthProbe probe = resolver == null
                ? entry -> java.util.concurrent.CompletableFuture.completedFuture(
                        registry.get(entry.name()).isPresent())
                : new A2aCardHealthProbe(resolver);
        RemoteMemberLifecycleManager manager = new RemoteMemberLifecycleManager(registry, probe);
        registry.getAll().forEach(entry -> manager.observe(entry.name()));
        return manager;
    }

    @Bean
    RemoteMemberCatalogListener remoteMemberCatalogListener(RemoteMemberLifecycleManager lifecycle) {
        return new RemoteMemberCatalogListener(lifecycle);
    }

    @Bean
    AgentRuntimeLocalMemberTransport agentRuntimeLocalMemberTransport(ServeOrchestrator orchestrator,
            ScopedTeamToolRuntime teamTools) {
        return new AgentRuntimeLocalMemberTransport(orchestrator, teamTools);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.tests;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.server.SwarmAgentApplication;
import com.openjiuwen.swarm.server.team.AgentRuntimeA2aMemberTransport;
import com.openjiuwen.swarm.server.team.AgentRuntimeLocalMemberTransport;
import com.openjiuwen.swarm.server.team.RemoteMemberLifecycleManager;
import com.openjiuwen.swarm.server.team.TeamConversationService;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.nio.file.Path;

/** Verifies the production Spring Boot context exposes the complete Team execution plane. */
@Tag("integration")
class TeamRuntimeProductionContextIT {
    @TempDir
    Path temporaryDirectory;

    @Test
    void wiresAgentRuntimeAndTeamLifecycleBeansInTheProductionApplication() {
        Path originalHome = Paths.getUserHome();
        Paths.setUserHome(temporaryDirectory, false);
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(SwarmAgentApplication.class)
                .web(WebApplicationType.NONE)
                .properties("spring.application.name=team-runtime-context-it", "spring.main.banner-mode=off")
                .run()) {
            assertThat(context.getBean(A2ARemoteAgentCardRegistry.class)).isNotNull();
            assertThat(context.getBean(RemoteAgentCaller.class)).isNotNull();
            assertThat(context.getBean(ServeOrchestrator.class)).isNotNull();
            assertThat(context.getBean(AgentRuntimeLocalMemberTransport.class)).isNotNull();
            assertThat(context.getBean(AgentRuntimeA2aMemberTransport.class)).isNotNull();
            assertThat(context.getBean(RemoteMemberLifecycleManager.class)).isNotNull();
            assertThat(context.containsBean("remoteMemberCatalogListener")).isTrue();
            assertThat(context.containsBean("coreTeamToolsAdapter")).isTrue();
            assertThat(context.getBeanFactory().getDependenciesForBean("scopedTeamToolRuntime"))
                    .contains("teamRunCoordinator", "teamEntityStore", "coreTeamToolsAdapter");
            assertThat(context.getBean(TeamConversationService.class)).isNotNull();
            assertThat(context.getBeanFactory().getDependenciesForBean("teamConversationService"))
                    .contains("agentRuntimeLocalMemberTransport", "agentRuntimeA2aMemberTransport");
        } finally {
            Paths.setUserHome(originalHome, false);
        }
    }
}

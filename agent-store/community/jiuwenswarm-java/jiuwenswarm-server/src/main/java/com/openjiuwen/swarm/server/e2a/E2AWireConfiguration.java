/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.e2a;

import com.openjiuwen.service.spec.lifecycle.AgentReadiness;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.swarm.common.concurrent.Threads;
import com.openjiuwen.swarm.common.extensions.ExtensionRegistry;
import com.openjiuwen.swarm.common.session.FileSessionStore;
import com.openjiuwen.swarm.common.session.SessionStore;
import com.openjiuwen.swarm.common.project.ProjectDiffService;
import com.openjiuwen.swarm.server.runtime.skill.SkillManager;
import com.openjiuwen.swarm.server.team.TeamControlService;
import com.openjiuwen.swarm.server.team.TeamConversationService;
import com.openjiuwen.swarm.server.team.TeamHistoryService;
import com.openjiuwen.swarm.server.runtime.evolution.EvolutionApplier;
import com.openjiuwen.swarm.server.runtime.evolution.EvolutionWorkflowService;
import com.openjiuwen.swarm.server.runtime.evolution.FileEvolutionWorkflowStore;
import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

import java.util.concurrent.ExecutorService;

/**
 * Registers the E2A WebSocket ingress endpoint so the gateway can connect
 * to the swarm server using its native wire protocol.
 *
 * <p>The endpoint is exposed at {@code ws://<host>:<port>/ws} (matching the
 * gateway's default {@code AGENT_SERVER_URL} shape). When a gateway client
 * connects, it receives a {@code connection.ack} frame immediately, then can
 * send {@link com.openjiuwen.swarm.common.e2a.E2AEnvelope} frames which are
 * translated into {@link com.openjiuwen.service.spec.dto.ServeRequest}s and
 * dispatched to the {@link ServeOrchestrator}.
 *
 * <p>This configuration is active whenever the servlet WebSocket stack is present. Session and history RPCs remain
 * available without an LLM key; only {@code chat.send} requires an initialized agent.
 *
 * <p>The {@link E2AWireHandler} bean is created with {@link Lazy} to avoid a
 * circular dependency during WebSocket registration; the handler is resolved
 * when a client connects, by which time the orchestrator is available.
 *
 * <p>The dispatcher pool size is bounded so an LLM stream burst cannot starve
 * pong responses on the underlying Tomcat WS connection. See
 * {@link E2AWireHandler#getSendTimeLimit} for the send time limit and the
 * {@link org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator}
 * queue for backpressure.
 *
 * @since 0.2.0
 */
@Configuration
@EnableWebSocket
@ConditionalOnClass(name = "org.springframework.web.socket.WebSocketHandler")
public class E2AWireConfiguration implements WebSocketConfigurer {

    private static final Logger log = LoggerFactory.getLogger(E2AWireConfiguration.class);

    /** WS path the gateway connects to. */
    public static final String WS_PATH = "/ws";

    /** Default dispatcher executor pool size for chat.send off-load. */
    public static final int DEFAULT_DISPATCH_POOL_SIZE = 4;

    private final ObjectProvider<E2AWireHandler> handlerProvider;

    /**
     * @param handlerProvider lazy provider for the E2A wire handler
     * @since 0.2.0
     */
    public E2AWireConfiguration(@Lazy ObjectProvider<E2AWireHandler> handlerProvider) {
        this.handlerProvider = handlerProvider;
        log.info("E2A wire endpoint configured at path={}", WS_PATH);
    }

    /**
     * Creates the E2A wire handler backed by the serve orchestrator.
     *
     * <p>Marked {@link Lazy} so registration-time resolution does not trigger
     * a circular bean dependency.
     *
     * @param orchestratorProvider the serve orchestrator provider
     * @param readinessProvider   the agent readiness provider
     * @return the handler
     * @since 0.2.0
     */
    @Bean
    @Lazy
    E2AWireHandler e2aWireHandler(ObjectProvider<ServeOrchestrator> orchestratorProvider,
        ObjectProvider<AgentReadiness> readinessProvider,
        ObjectProvider<ExtensionRegistry> extensionRegistryProvider,
        E2ARequestDispatcher dispatcher,
        @Qualifier("e2aDispatchExecutor") ObjectProvider<ExecutorService> dispatchExecutorProvider) {
        return new E2AWireHandler(orchestratorProvider, readinessProvider,
                extensionRegistryProvider, dispatcher,
                dispatchExecutorProvider.getIfAvailable());
    }

    /** Shared file store; Gateway and AgentServer resolve the same JIUWENSWARM_JAVA_DATA_DIR layout. */
    @Bean
    SessionStore sessionStore() {
        return new FileSessionStore();
    }

    /** Typed RPC dispatcher whose lifecycle owns all active streams. */
    @Bean(destroyMethod = "shutdown")
    E2ARequestDispatcher e2aRequestDispatcher(ObjectProvider<ServeOrchestrator> orchestratorProvider,
            ObjectProvider<AgentReadiness> readinessProvider, SessionStore sessionStore,
            SkillManager skillManager,
            TeamControlService teamControlService,
            TeamConversationService teamConversationService,
            TeamHistoryService teamHistoryService,
            ObjectProvider<com.openjiuwen.swarm.server.runtime.plugin.PluginReloadService>
                    pluginReloadServiceProvider,
            @Qualifier("e2aSenderExecutor") ObjectProvider<ExecutorService> senderExecutorProvider) {
        ExecutorService senderExecutor = senderExecutorProvider.getIfAvailable();
        return new E2ARequestDispatcher(orchestratorProvider, readinessProvider, sessionStore,
                com.openjiuwen.swarm.common.ModelConfiguration::isConfigured,
                new EvolutionWorkflowService(new FileEvolutionWorkflowStore(
                        Paths.getAgentWorkspaceDir().resolve("evolution")), EvolutionApplier.unavailable()),
                senderExecutor, skillManager, teamControlService, teamConversationService, teamHistoryService,
                new ProjectDiffService(), pluginReloadServiceProvider.getIfAvailable());
    }

    /**
     * Executor used by {@link E2AWireHandler} to off-load dispatch work so the
     * WS I/O thread can keep reading ping/pong frames during long orchestrator calls.
     */
    @Bean("e2aDispatchExecutor")
    ExecutorService e2aDispatchExecutor() {
        return Threads.newFixedDaemonExecutor("e2a-dispatch-", DEFAULT_DISPATCH_POOL_SIZE);
    }

    /**
     * Executor used by {@link E2ARequestDispatcher} to off-load outbound chunk sends
     * from agent-core-java's runner thread. Sized for concurrent chat.send streams.
     */
    @Bean("e2aSenderExecutor")
    ExecutorService e2aSenderExecutor() {
        return Threads.newFixedDaemonExecutor("e2a-sender-", DEFAULT_DISPATCH_POOL_SIZE);
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handlerProvider.getIfAvailable(), WS_PATH)
            .setAllowedOrigins("*");
    }
}

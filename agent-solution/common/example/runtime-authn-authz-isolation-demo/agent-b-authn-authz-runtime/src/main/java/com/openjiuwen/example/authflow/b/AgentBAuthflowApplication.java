/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.authflow.b;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.example.authflow.common.AuthflowAgentHandler;
import com.openjiuwen.example.authflow.common.DemoAuthnFilter;
import com.openjiuwen.example.authflow.common.DemoPolicy;
import com.openjiuwen.example.authflow.common.DemoTokenService;
import com.openjiuwen.example.authflow.common.MockAuthflowModelClient;
import com.openjiuwen.example.authflow.common.MockModelSupport;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;
import com.openjiuwen.service.adapters.agentcore.ext.extension.AgentInstanceCustomizer;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;

import java.util.Set;

/**
 * Authflow demo worker runtime (agent-b).
 *
 * <p>Accepts only authenticated agent-to-agent traffic: the filter verifies agent-a's
 * service token, entry authorization enforces tenant isolation, and a rail checks the
 * propagated caller's roles before each order tool runs. No runtime or core code is
 * modified.</p>
 *
 * @since 2026-10-21
 */
@SpringBootApplication
public class AgentBAuthflowApplication {
    /** IdentityScope namespace of this runtime. */
    public static final String NAMESPACE = "agent-b";

    /** Mock provider name; distinct from agent-a's so both can register in one JVM. */
    static final String MOCK_PROVIDER = "authflow-mock-b";

    /** Paths that need no bearer token: agent card, error dispatch. */
    private static final Set<String> SKIP_PATHS = Set.of("/.well-known", "/error");

    /**
     * Entry point.
     *
     * @param args command line arguments
     */
    public static void main(String[] args) {
        SpringApplication.run(AgentBAuthflowApplication.class, args);
    }

    /**
     * Creates the token service sharing the demo signing secret with agent-a.
     *
     * @return the token service
     */
    @Bean
    DemoTokenService demoTokenService() {
        return new DemoTokenService();
    }

    /**
     * Registers the mock model factory and creates the handler for this runtime.
     *
     * @return the agent handler; opens the IdentityScope rails read the caller from
     */
    @Bean
    AgentHandler authflowHandler() {
        MockModelSupport.registerFactoryOnce(MOCK_PROVIDER, MockAuthflowModelClient.Behavior.WORKER);
        return new AuthflowAgentHandler(buildDeepAgent(), NAMESPACE);
    }

    static DeepAgent buildDeepAgent() {
        DeepAgentConfig config = DeepAgentConfig.builder()
                .systemPrompt("You are agent-b, the authflow demo worker. Execute order actions through tools.")
                .maxIterations(8)
                .enableTaskLoop(true)
                .completionTimeout(300.0)
                .workspacePath("target/agent-b-authn-authz-workspace")
                .model(MockModelSupport.modelConfig("authflow-b-model"))
                .backend(MockModelSupport.backendConfig(MOCK_PROVIDER))
                .build();
        Workspace workspace = Workspace.builder()
                .rootPath("target/agent-b-authn-authz-workspace")
                .language("en-US")
                .build();
        AgentCard card = AgentCard.builder()
                .id("agent-b")
                .name("AgentBAuthflow")
                .description("Authflow demo worker runtime with role-checked order tools")
                .build();
        return new DeepAgent(card, config, workspace);
    }

    /**
     * Ingress authorization on the A2A endpoint; the callee-side flag turns on the
     * tenant isolation rule.
     *
     * @return authorizer delegating to the demo policy
     */
    @Bean
    FineGrainedAuthorizer fineGrainedAuthorizer() {
        return request -> DemoPolicy
                .authorizeEntry(request.userId(), request.tenantId(), request.resource(), request.action(), true)
                .toAuthorizationResult();
    }

    /**
     * Registers the tool authorization rail and the business tools on every agent
     * instance the runtime creates.
     *
     * @return instance customizer
     */
    @Bean
    AgentInstanceCustomizer orderToolCustomizer() {
        return (agentId, actualAgent) -> {
            if (actualAgent instanceof DeepAgent deepAgent) {
                deepAgent.getAgent().registerRail(new ToolAuthzRail(NAMESPACE));
                deepAgent.registerHarnessTool(OrderTools.queryOrder());
                deepAgent.registerHarnessTool(OrderTools.deleteOrder());
            }
        };
    }

    /**
     * Ingress service authentication: verifies the bearer service token and accepts
     * only the trusted agent-a subject. The propagated identity headers ride on this
     * authenticated channel.
     *
     * @param tokens token service
     * @return filter registration
     */
    @Bean
    FilterRegistrationBean<DemoAuthnFilter> demoAuthnFilter(DemoTokenService tokens) {
        DemoAuthnFilter filter = new DemoAuthnFilter(tokens, DemoTokenService.TYPE_SERVICE,
                Set.of("agent-a"), SKIP_PATHS);
        FilterRegistrationBean<DemoAuthnFilter> registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns("/*");
        registration.setOrder(0);
        return registration;
    }
}

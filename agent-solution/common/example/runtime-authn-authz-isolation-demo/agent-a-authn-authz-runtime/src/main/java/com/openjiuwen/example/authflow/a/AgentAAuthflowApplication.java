/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.authflow.a;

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
import com.openjiuwen.service.spec.security.AuthorizationRequest;
import com.openjiuwen.service.spec.security.ExternalAuthenticator;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;

/**
 * Authflow demo entry runtime (agent-a).
 *
 * <p>Wires, through extension points only: ingress user authentication (bearer token
 * filter), ingress authorization ({@code FineGrainedAuthorizer} on {@code @AuthorizedResource}
 * endpoints), an outbound service credential for A2A calls ({@code ExternalAuthenticator}),
 * per-request identity propagation ({@code A2APropagationHeaderProvider}), and a
 * delegation rail that checks the caller's delegate role before the remote tool runs.
 * No runtime or core code is modified.</p>
 *
 * @since 2026-10-21
 */
@SpringBootApplication
public class AgentAAuthflowApplication {
    /** IdentityScope namespace of this runtime. */
    public static final String NAMESPACE = "agent-a";

    /** Mock provider name; distinct from agent-b's so both can register in one JVM. */
    static final String MOCK_PROVIDER = "authflow-mock-a";

    /** Paths that need no bearer token: token issuer, agent card, error dispatch. */
    private static final String[] SKIP_PATHS = {"/demo/token", "/.well-known", "/error"};

    /**
     * Entry point.
     *
     * @param args command line arguments
     */
    public static void main(String[] args) {
        SpringApplication.run(AgentAAuthflowApplication.class, args);
    }

    /**
     * Creates the token service sharing the demo signing secret with agent-b.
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
     * @param tokens token service
     * @return the agent handler; opens the IdentityScope rails read the caller from
     */
    @Bean
    AgentHandler authflowHandler(DemoTokenService tokens) {
        MockModelSupport.registerFactoryOnce(MOCK_PROVIDER, MockAuthflowModelClient.Behavior.ENTRY);
        return new AuthflowAgentHandler(buildDeepAgent(), NAMESPACE);
    }

    static DeepAgent buildDeepAgent() {
        DeepAgentConfig config = DeepAgentConfig.builder()
                .systemPrompt("You are agent-a, the authflow demo entry. Delegate DELEGATE requests to agent-b.")
                .maxIterations(8)
                .enableTaskLoop(true)
                .completionTimeout(300.0)
                .workspacePath("target/agent-a-authn-authz-workspace")
                .model(MockModelSupport.modelConfig("authflow-a-model"))
                .backend(MockModelSupport.backendConfig(MOCK_PROVIDER))
                .build();
        Workspace workspace = Workspace.builder()
                .rootPath("target/agent-a-authn-authz-workspace")
                .language("en-US")
                .build();
        AgentCard card = AgentCard.builder()
                .id("agent-a")
                .name("AgentAAuthflow")
                .description("Authflow demo entry runtime delegating to agent-b")
                .build();
        return new DeepAgent(card, config, workspace);
    }

    /**
     * Ingress authorization on {@code @AuthorizedResource} endpoints (query, a2a).
     *
     * @return authorizer delegating to the demo policy
     */
    @Bean
    FineGrainedAuthorizer fineGrainedAuthorizer() {
        return request -> entryDecision(request).toAuthorizationResult();
    }

    private static DemoPolicy.Decision entryDecision(AuthorizationRequest request) {
        return DemoPolicy.authorizeEntry(request.userId(), request.tenantId(), request.resource(), request.action(),
                false);
    }

    /**
     * Outbound credential for A2A calls to agent-b: a service token agent-b's filter
     * accepts (service regime, trusted subject {@code agent-a}).
     *
     * @param tokens token service
     * @return authenticator supplying the Authorization header
     */
    @Bean
    ExternalAuthenticator serviceTokenAuthenticator(DemoTokenService tokens) {
        return new ServiceTokenAuthenticator(tokens);
    }

    /**
     * Registers the delegation rail on every agent instance the runtime creates.
     *
     * @return instance customizer
     */
    @Bean
    com.openjiuwen.service.adapters.agentcore.ext.extension.AgentInstanceCustomizer delegateGuardCustomizer() {
        return (agentId, actualAgent) -> {
            if (actualAgent instanceof DeepAgent deepAgent) {
                deepAgent.getAgent().registerRail(new DelegateGuardRail(NAMESPACE));
            }
        };
    }

    /**
     * Propagates the verified caller identity to agent-b as A2A headers, read from the
     * outbound request's own JSON-RPC metadata.
     *
     * @return lifecycle bean owning the registry registration
     */
    @Bean
    IdentityPropagationProvider identityPropagationProvider() {
        return new IdentityPropagationProvider();
    }

    /**
     * Ingress user authentication: verifies the bearer token and injects the identity
     * headers the runtime reads for authorization.
     *
     * @param tokens token service
     * @return filter registration
     */
    @Bean
    FilterRegistrationBean<DemoAuthnFilter> demoAuthnFilter(DemoTokenService tokens) {
        DemoAuthnFilter filter = new DemoAuthnFilter(tokens, DemoTokenService.TYPE_USER, java.util.Set.of(),
                java.util.Set.of(SKIP_PATHS));
        FilterRegistrationBean<DemoAuthnFilter> registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns("/*");
        registration.setOrder(0);
        return registration;
    }
}

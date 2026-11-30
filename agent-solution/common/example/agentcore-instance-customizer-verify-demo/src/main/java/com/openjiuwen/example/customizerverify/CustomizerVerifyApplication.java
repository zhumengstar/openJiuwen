/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.customizerverify;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentInstanceManager;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hosts two independent DeepAgent instances in one Runtime process so that the FEAT-056
 * {@code AgentInstanceCustomizer} hook can be exercised on the real hosted A2A path.
 *
 * <p>This module is a test verification harness, not product code. It never modifies the
 * runtime; it only declares hosted handlers and (via {@link ExternalInstanceCustomizers})
 * an external customizer selected by configuration.
 *
 * @since 0.1.2
 */
@SpringBootApplication(scanBasePackages = {"com.openjiuwen.service.app",
        "com.openjiuwen.example.customizerverify"})
@EnableConfigurationProperties(VerifyDemoProperties.class)
public class CustomizerVerifyApplication {
    private static final Logger LOG = LoggerFactory.getLogger(CustomizerVerifyApplication.class);

    public static void main(String[] args) {
        SpringApplication.run(CustomizerVerifyApplication.class, args);
    }

    @Bean(name = "verifyAgentA", destroyMethod = "")
    AgentHandler verifyAgentA(VerifyDemoProperties properties,
            org.springframework.beans.factory.ObjectProvider<AgentInstanceManager> managers) {
        JiuwenCoreAgentExtHandler handler =
                new JiuwenCoreAgentExtHandler(buildAgent("verify-core-a", "VERIFY_AGENT_A", properties));
        // 显式配对：托管默认 Agent 的按任务扩展必须由这种显式配对启用，不能靠全局 Bean 自动切换。
        managers.ifAvailable(handler::setAgentManager);
        return handler;
    }

    @Bean(name = "verifyAgentB", destroyMethod = "")
    @ConditionalOnProperty(prefix = "verify", name = "deployment", havingValue = "hosted",
            matchIfMissing = true)
    AgentHandler verifyAgentB(VerifyDemoProperties properties) {
        return new JiuwenCoreAgentExtHandler(buildAgent("verify-core-b", "VERIFY_AGENT_B", properties));
    }

    @Bean
    @ConditionalOnProperty(prefix = "verify", name = "deployment", havingValue = "hosted",
            matchIfMissing = true)
    HostedAgentDefinitions hostedAgentDefinitions(@Qualifier("verifyAgentA") AgentHandler agentA,
            @Qualifier("verifyAgentB") AgentHandler agentB,
            @org.springframework.beans.factory.annotation.Value("${verify.default-agent:}") String defaultAgent) {
        HostedAgentDefinitions.Builder builder = HostedAgentDefinitions.builder()
                .add("agent-a", agentA)
                .add("agent-b", agentB);
        if (defaultAgent != null && !defaultAgent.isBlank()) {
            builder.defaultAgent(defaultAgent);
        }
        return builder.build();
    }

    /**
     * 非托管按任务工厂：仅在 {@code verify.agent-manager=true} 时注册，供运行期失败路径验证。
     * singleton 形态下该 Bean 会被 {@link JiuwenCoreAgentExtHandler} 自动配对为任务管理器。
     *
     * @param properties 验证宿主配置
     * @return 按任务实例管理器
     */
    @Bean
    @ConditionalOnProperty(prefix = "verify", name = "agent-manager", havingValue = "true")
    AgentInstanceManager verifyAgentInstanceManager(VerifyDemoProperties properties) {
        return new AgentInstanceManager(new AgentFactory() {
            private final AtomicInteger created = new AtomicInteger();

            @Override
            public Object create() {
                int index = created.incrementAndGet();
                if ("plain".equalsIgnoreCase(properties.getFactoryAgentType())) {
                    // FR-11：故意产出非 BaseAgent/DeepAgent 的对象，验证类型边界在业务回调前失败。
                    return new Object();
                }
                return buildAgent("verify-task-" + index, "VERIFY_TASK_AGENT_" + index, properties);
            }

            @Override
            public void destroy(Object agent) {
                LOG.info("VERIFY_FACTORY_DESTROY invoked throwConfigured={}",
                        properties.isFactoryDestroyThrows());
                if (properties.isFactoryDestroyThrows()) {
                    throw new IllegalStateException("VERIFY_FACTORY_DESTROY_FAILED");
                }
                if (agent instanceof DeepAgent deepAgent) {
                    deepAgent.destroy();
                }
            }
        });
    }

    private static DeepAgent buildAgent(String coreId, String identity, VerifyDemoProperties properties) {
        properties.requireConfigured();
        String workspacePath = Path.of(properties.getWorkspacePath(), identity).toString();
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("model", properties.getModelName());
        model.put("temperature", 0.0);
        model.put("top_p", 0.1);
        Map<String, Object> backend = new LinkedHashMap<>();
        backend.put("provider", properties.getProvider());
        backend.put("api_key", properties.getApiKey());
        backend.put("api_base", properties.getApiBase());
        backend.put("verify_ssl", properties.isSslVerify());
        backend.put("timeout", 120L);
        String prompt = "You are " + identity + ". Answer briefly and do not create a plan.";
        DeepAgentConfig config = DeepAgentConfig.builder()
                .systemPrompt(prompt)
                .maxIterations(properties.getMaxIterations())
                .enableTaskLoop(true)
                .enableTaskPlanning(false)
                .workspacePath(workspacePath)
                .model(model)
                .backend(backend)
                .build();
        AgentCard card = AgentCard.builder()
                .id(coreId)
                .name(coreId)
                .description("FEAT-056 hosted instance customizer verification instance " + identity)
                .build();
        return new DeepAgent(card, config, Workspace.builder().rootPath(workspacePath).build());
    }
}

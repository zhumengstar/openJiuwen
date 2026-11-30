/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.agentfw;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentCallbackEvent;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentInstanceManager;
import com.openjiuwen.service.adapters.agentcore.ext.extension.AgentInstanceCustomizer;
import com.openjiuwen.service.spec.dto.ServeRequest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Verifies Core rail isolation and ownership of private and shared tools.
 *
 * @since 0.1.2
 */
class AgentInstanceCustomizerCoreTest {
    @TempDir
    Path workspace;

    @Test
    void taskCapabilitiesStayIsolatedAndSharedToolsFollowOwnership() throws Exception {
        List<CountingRail> rails = new ArrayList<>();
        String sharedId = "shared-" + UUID.randomUUID();
        AgentInstanceManager manager = new AgentInstanceManager(agentFactory());
        var handler = new JiuwenCoreAgentExtHandler(new Object());
        handler.setAgentManager(manager);
        handler.configureInstanceCustomization("business", List.of(capabilities(rails, sharedId)));
        handler.start();
        var firstToken = handler.prepareTask(request("one"));
        var secondToken = handler.prepareTask(request("two"));
        DeepAgent first = assertInstanceOf(DeepAgent.class, manager.get("one"));
        DeepAgent second = assertInstanceOf(DeepAgent.class, manager.get("two"));
        String firstId = first.getCard().getId();
        String secondId = second.getCard().getId();
        try {
            assertThat(rails).hasSize(2);
            assertThat(rails.get(0)).isNotSameAs(rails.get(1));
            fire(first, "other");
            fire(first, "search");
            fire(second, "search");
            assertThat(rails.get(0).calls).isEqualTo(1);
            assertThat(rails.get(1).calls).isEqualTo(1);
            assertThat(rails.get(0).inits).isEqualTo(1);
            assertThat(call("private-" + firstId)).isEqualTo(firstId);
            assertThat(call("private-" + secondId)).isEqualTo(secondId);
            // Same resource ID with a conflicting tool definition is rejected by Core.
            assertThatThrownBy(() -> second.registerHarnessTool(tool(sharedId, "conflicting_name", "other")))
                    .isInstanceOf(RuntimeException.class);
            handler.completeTask(firstToken);
            assertThat(rails.get(0).uninits).isEqualTo(1);
            assertThat(Runner.callbackFramework().listCallbacks(event(first))).isEmpty();
            assertThat(Runner.callbackFramework().listCallbacks(event(second))).isNotEmpty();
            fire(second, "search");
            assertThat(rails.get(1).calls).isEqualTo(2);
            assertThat(call("private-" + secondId)).isEqualTo(secondId);
            assertThat(call(sharedId)).isEqualTo("shared-result");
            handler.completeTask(secondToken);
            assertThat(rails.get(1).uninits).isEqualTo(1);
            assertThat(Runner.callbackFramework().listCallbacks(event(second))).isEmpty();
            assertThat(Runner.resourceMgr().getTool(sharedId)).isNull();
            assertThat(Runner.resourceMgr().getTool("private-" + firstId)).isNull();
            assertThat(Runner.resourceMgr().getTool("private-" + secondId)).isNull();
        } finally {
            handler.completeTask(firstToken);
            handler.completeTask(secondToken);
            handler.stop();
        }
    }

    private AgentFactory agentFactory() {
        return new AgentFactory() {
            @Override
            public Object create() {
                String id = UUID.randomUUID().toString();
                return new DeepAgent(AgentCard.builder().id(id).name("CustomizerTest").build(),
                        DeepAgentConfig.builder().enableTaskLoop(false)
                                .backend(Map.of("provider", "OpenAI", "api_key", "unused-unit-test-key",
                                        "api_base", "https://example.invalid"))
                                .model(Map.of("model", "unused-unit-test-model")).build(),
                        Workspace.builder().rootPath(workspace.resolve(id).toString()).build());
            }

            @Override
            public void destroy(Object agent) {
                assertInstanceOf(DeepAgent.class, agent).destroy();
            }
        };
    }

    private static AgentInstanceCustomizer capabilities(List<CountingRail> rails, String sharedId) {
        return (id, actual) -> {
            assertThat(id).isEqualTo("business");
            DeepAgent agent = assertInstanceOf(DeepAgent.class, actual);
            assertThat(agent.isInitialized()).isTrue();
            CountingRail rail = new CountingRail();
            rails.add(rail);
            agent.getAgent().registerRail(rail);
            agent.registerHarnessTool(tool("private-" + agent.getCard().getId(),
                    "private_tool", agent.getCard().getId()));
            agent.registerHarnessTool(tool(sharedId, "shared_tool", "shared-result"));
        };
    }

    private static LocalFunction tool(String id, String name, String result) {
        return new LocalFunction(ToolCard.builder().id(id).name(name).description("test tool")
                .inputParams(Map.of("type", "object", "properties", Map.of())).build(), inputs -> result);
    }

    private static Object call(String id) throws Exception {
        return assertInstanceOf(Tool.class, Runner.resourceMgr().getTool(id)).invoke(Map.of(), Map.of());
    }

    private static String event(DeepAgent agent) {
        return agent.getAgent().getAgentCallbackManager().agentEventName(AgentCallbackEvent.BEFORE_TOOL_CALL);
    }

    private static void fire(DeepAgent agent, String name) {
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolName(name);
        AgentCallbackContext.builder().agent(agent.getAgent())
                .inputs(inputs).build()
                .fire(AgentCallbackEvent.BEFORE_TOOL_CALL);
    }

    private static ServeRequest request(String id) {
        var request = new ServeRequest();
        request.setConversationId(id);
        return request;
    }

    private static final class CountingRail extends AgentRail {
        private int inits;
        private int uninits;
        private int calls;

        @Override
        public void init(Object agent) {
            inits++;
        }

        @Override
        public void beforeToolCall(AgentCallbackContext context) {
            if (context.getInputs() instanceof ToolCallInputs input && "search".equals(input.getToolName())) {
                calls++;
            }
        }

        @Override
        public void uninit(Object agent) {
            uninits++;
        }
    }
}

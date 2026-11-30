/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.kvcache.KVCacheTypes;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.RunnerConfig;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.checkpointer.Checkpointer;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.core.session.checkpointer.InMemoryCheckpointer;
import com.openjiuwen.core.session.interaction.InteractionOutput;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.ToolCallInterruptRequest;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.da.config.DaEngineConfiguration;
import com.openjiuwen.da.config.DaInitResult;
import com.openjiuwen.da.config.DaPermissionHost;
import com.openjiuwen.da.config.DaProperties;
import com.openjiuwen.da.factory.DaAgentFactory;
import com.openjiuwen.da.skill.DaSkillMaterializer;
import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextHolder;
import com.openjiuwen.da.toolcontext.DaToolContextRail;
import com.openjiuwen.da.toolcontext.DaToolContextRegistry;
import com.openjiuwen.da.tools.DaSessionWorkspace;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.rails.security.PermissionInterruptRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.security.PermissionFactory;
import com.openjiuwen.harness.subagents.SubAgentConfig;
import com.openjiuwen.harness.tools.subagent.TaskTool;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 插件子 Agent 经主模型 task_tool 调用分派与权限拦截测试。
 *
 * @since 2026-10-30
 */
class DaPluginSubagentExecutionTest {
    @TempDir
    Path tempDir;

    private final List<DeepAgent> agents = new ArrayList<>();
    private final List<String> toolIds = new ArrayList<>();
    private final List<PermissionResumeFixture> permissionFixtures = new ArrayList<>();
    private Checkpointer previousCheckpointer;

    @BeforeEach
    void useIsolatedCheckpointer() {
        previousCheckpointer = CheckpointerFactory.getCheckpointer();
        CheckpointerFactory.setDefaultCheckpointer(mock(Checkpointer.class));
        Runner.setConfig(RunnerConfig.DEFAULT);
        // 全局工具注册表跨用例共享：清掉可能残留的同名工具，避免 task_tool 注册子 Agent 工具时定义冲突
        Runner.resourceMgr().removeTool("bash", null, TagMatchStrategy.ALL, true);
    }

    @AfterEach
    void releaseAgentsAndTools() {
        for (PermissionResumeFixture fixture : permissionFixtures) {
            fixture.close();
        }
        for (int index = agents.size() - 1; index >= 0; index--) {
            agents.get(index).destroy();
        }
        for (String toolId : toolIds) {
            Runner.resourceMgr().removeTool(toolId, null, TagMatchStrategy.ALL, true);
        }
        CheckpointerFactory.setDefaultCheckpointer(previousCheckpointer);
    }

    @Test
    void taskTool_singletonAndTaskFactory_dispatchToPluginChild() throws Exception {
        AtomicInteger childCalls = new AtomicInteger();
        Model childModel = scriptedModel(messages -> {
            childCalls.incrementAndGet();
            return new AssistantMessage("plugin-child-done");
        });
        SubAgentConfig child = pluginChild("dispatch-child", childModel);
        LocalFunction resolvedTool = newTool("dispatch_read", new AtomicInteger());
        child.setTools(new ArrayList<>(List.of(resolvedTool)));
        DeepAgentConfig config = parentConfig(child, scriptedParentModel());
        DeepAgent singleton = track(HarnessFactory.createDeepAgent(parentCard("dispatch-parent"), config, null));
        DaAgentFactory.registerPluginTaskTool(singleton);
        DeepAgent task = track(asDeepAgent(newFactory(singleton, config).create()));

        Tool singletonTaskTool = requiredTaskTool(singleton);
        Tool taskFactoryTaskTool = requiredTaskTool(task);
        assertThat(taskFactoryTaskTool).isNotSameAs(singletonTaskTool);
        assertThat(singletonTaskTool.getCard().getName()).isEqualTo("task_tool");
        assertThat(singletonTaskTool.getCard().getDescription())
                .startsWith("Launch a new subagent")
                .contains("dispatch-child", "dispatch_read")
                .doesNotContain("{available_agents}");
        assertThat(Runner.resourceMgr().getTool(singletonTaskTool.getCard().getId())).isSameAs(singletonTaskTool);
        assertThat(Runner.resourceMgr().getTool(taskFactoryTaskTool.getCard().getId())).isSameAs(taskFactoryTaskTool);

        Map<String, Object> singletonResult = invoke(singleton, "singleton-session");
        Map<String, Object> taskResult = invoke(task, "task-session");

        assertThat(singletonResult.get("output")).asString().contains("plugin-child-done");
        assertThat(taskResult.get("output")).asString().contains("plugin-child-done");
        assertThat(childCalls.get()).isEqualTo(2);
    }

    @Test
    void taskTool_withoutSubagents_isNotRegistered() throws Exception {
        DeepAgentConfig config = DeepAgentConfig.builder()
                .workspacePath(tempDir.toString())
                .autoCreateWorkspace(false)
                .build();
        DeepAgent singleton = track(HarnessFactory.createDeepAgent(parentCard("empty-parent"), config, null));
        DeepAgent task = track(asDeepAgent(newFactory(singleton, config).create()));

        assertThat(task.getTools()).doesNotContainKey("task_tool");
    }

    @Test
    void permissionAsk_childWriteTool_doesNotExecuteBeforeApproval() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        LocalFunction bash = newTool("bash", executions);
        Model childModel = scriptedModel(messages -> AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(ToolCall.builder()
                        .id("child-write")
                        .name("bash")
                        .arguments("{\"command\":\"printf blocked\"}")
                        .build()))
                .finishReason("tool_calls")
                .build());
        SubAgentConfig child = pluginChild("ask-child", childModel);
        child.setTools(new ArrayList<>(List.of(bash)));
        PermissionInterruptRail permission = PermissionFactory.buildPermissionInterruptRail(
                permissions(), DaPermissionHost.create(tempDir, List.of()), tempDir);
        child.setRails(new ArrayList<>(List.of(permission)));
        DeepAgent parent = track(HarnessFactory.createDeepAgent(
                parentCard("ask-parent"), parentConfig(child, null), null));
        DeepAgent actualChild = track(parent.createSubagent("ask-child", "ask-child-session"));

        Map<String, Object> result = asMap(actualChild.invoke(Map.of(
                "query", "run the command", "conversation_id", "ask-child-session")));

        assertThat(result.get("result_type")).isEqualTo("interrupt");
        assertThat(executions.get()).isZero();
    }

    @Test
    void permissionAsk_allowResume_executesOnceInCurrentSessionWorkspace() throws Exception {
        PermissionResumeFixture fixture = new PermissionResumeFixture("allow");

        Map<String, Object> interrupted = fixture.invokeParent();
        fixture.assertInterrupt(interrupted);
        Map<String, Object> resumed = fixture.resume(true);

        assertThat(resumed).containsEntry("result_type", "answer");
        assertThat(resumed.get("output")).asString().contains("child-finished:", "executed");
        fixture.assertAllowedExecution();
    }

    @Test
    void permissionAsk_denyResume_completesWithoutExecution() throws Exception {
        PermissionResumeFixture fixture = new PermissionResumeFixture("deny");

        Map<String, Object> interrupted = fixture.invokeParent();
        fixture.assertInterrupt(interrupted);
        Map<String, Object> resumed = fixture.resume(false);

        assertThat(resumed).containsEntry("result_type", "answer");
        assertThat(resumed.get("output")).asString().contains("child-finished:", "denied-by-user");
        fixture.assertDeniedExecution();
    }

    private DeepAgentConfig parentConfig(SubAgentConfig child, Model parentModel) {
        return DeepAgentConfig.builder()
                .language("en")
                .model(parentModel)
                .subagents(new ArrayList<>(List.of(child)))
                .workspacePath(tempDir.toString())
                .autoCreateWorkspace(false)
                .build();
    }

    private static SubAgentConfig pluginChild(String name, Model childModel) {
        return SubAgentConfig.builder()
                .agentCard(AgentCard.builder().id(name).name(name).description("Plugin child helper").build())
                .systemPrompt("Complete the delegated task.")
                .language("en")
                .model(childModel)
                .maxIterations(3)
                .isTaskLoopEnabled(true)
                .build();
    }

    private Model scriptedParentModel() throws Exception {
        return scriptedParentModel("dispatch-child");
    }

    private Model scriptedParentModel(String childName) throws Exception {
        return scriptedModel(messages -> {
            Optional<String> toolContent = lastToolContent(messages);
            if (toolContent.isPresent()) {
                return new AssistantMessage("parent-received:" + toolContent.orElseThrow());
            }
            return AssistantMessage.builder()
                    .content("")
                    .toolCalls(List.of(ToolCall.builder()
                            .id("delegate-1")
                            .name("task_tool")
                            .arguments("{\"subagent_type\":\"" + childName + "\","
                                    + "\"task_description\":\"return the child result\"}")
                            .build()))
                    .finishReason("tool_calls")
                    .build();
        });
    }

    private static Model scriptedModel(Script script) throws Exception {
        Model model = mock(Model.class);
        when(model.invoke(anyList(), any(ModelInvokeOptions.class)))
                .thenAnswer(invocation -> CompletableFuture.completedFuture(script.respond(invocation.getArgument(0))));
        return model;
    }

    private static Optional<String> lastToolContent(Object messages) {
        String content = null;
        if (messages instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof BaseMessage message && "tool".equals(message.getRole())) {
                    content = message.getContentAsString();
                }
            }
        }
        return Optional.ofNullable(content);
    }

    private LocalFunction newTool(String name, AtomicInteger executions) {
        toolIds.add(name);
        ToolCard card = ToolCard.builder()
                .id(name)
                .name(name)
                .description("counted plugin tool")
                .inputParams(Map.of("type", "object", "properties", Map.of(), "required", List.of()))
                .build();
        return new LocalFunction(card, (LocalFunction.ContextFunction) (inputs, kwargs) -> {
            executions.incrementAndGet();
            return Map.of("result", "executed");
        });
    }

    private static Map<String, Object> permissions() {
        return Map.of(
                "enabled", true,
                "defaults", Map.of("*", "allow"),
                "tools", Map.of("bash", "ask"));
    }

    private static AgentCard parentCard(String name) {
        return AgentCard.builder().id(name).name(name).description("Plugin dispatch parent").build();
    }

    private static Map<String, Object> invoke(DeepAgent agent, String sessionId) {
        return asMap(agent.getAgent().invoke(Map.of("query", "delegate", "conversation_id", sessionId), null));
    }

    private static Tool requiredTaskTool(DeepAgent agent) {
        Tool tool = agent.getTools().get("task_tool");
        assertThat(tool).isNotNull();
        return tool;
    }

    private DaAgentFactory newFactory(DeepAgent singleton, DeepAgentConfig config) {
        DaProperties properties = new DaProperties();
        properties.getEmbeddedTools().setEnabled(false);
        properties.getToolContext().setEnabled(false);
        DaInitResult initResult = new DaInitResult(singleton, config, singleton.getCard(), singleton.getAgent(), null);
        ObjectProvider<DaSkillMaterializer> materializers = mock(ObjectProvider.class);
        return new DaAgentFactory(initResult, false, false, null, null, null, properties,
                null, null, materializers);
    }

    private static KVCacheTypes.KVCacheRuntimeProtocol noOpKvRuntime() {
        KVCacheTypes.KVCacheRuntimeProtocol runtime = mock(KVCacheTypes.KVCacheRuntimeProtocol.class);
        when(runtime.prepare(any())).thenReturn(CompletableFuture.completedFuture(true));
        when(runtime.suspend(any())).thenReturn(CompletableFuture.completedFuture(true));
        when(runtime.release(any())).thenReturn(CompletableFuture.completedFuture(true));
        return runtime;
    }

    private static void enrichPluginSubagents(List<SubAgentConfig> subagents, DeepAgentConfig config,
            DaProperties properties) throws ReflectiveOperationException {
        java.lang.reflect.Method method = DaEngineConfiguration.class.getDeclaredMethod(
                "enrichPluginSubagents", List.class, DeepAgentConfig.class, DaProperties.class);
        method.setAccessible(true);
        method.invoke(null, subagents, config, properties);
    }

    private DeepAgent track(DeepAgent agent) {
        agents.add(agent);
        return agent;
    }

    private static DeepAgent asDeepAgent(Object created) {
        if (created instanceof DeepAgent agent) {
            return agent;
        }
        throw new AssertionError("expected DeepAgent");
    }

    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, item) -> result.put(String.valueOf(key), item));
            return result;
        }
        throw new AssertionError("expected Map result");
    }

    private static String onlyInterruptId(Map<String, Object> result) {
        Object value = result.get("interrupt_ids");
        if (value instanceof List<?> ids && ids.size() == 1 && ids.get(0) instanceof String id) {
            return id;
        }
        throw new AssertionError("expected one inner interrupt id but was: " + value);
    }

    private static ToolCallInterruptRequest interruptRequest(Map<String, Object> result) {
        Object value = result.get("state");
        if (!(value instanceof List<?> states) || states.size() != 1
                || !(states.get(0) instanceof OutputSchema schema)
                || !InterruptConstants.INTERACTION.equals(schema.getType())
                || !(schema.getPayload() instanceof InteractionOutput interaction)
                || !(interaction.getValue() instanceof ToolCallInterruptRequest request)) {
            throw new AssertionError("expected one resumable tool interaction but was: " + value);
        }
        return request;
    }

    private final class PermissionResumeFixture {
        private final String sessionId;
        private final String childName;
        private final String subSessionId;
        private final DaToolContext context;
        private final DeepAgent parent;
        private final AgentSession session;
        private final AtomicInteger executions = new AtomicInteger();
        private final AtomicInteger childModelCalls = new AtomicInteger();
        private final List<DaToolContext> childContexts = new ArrayList<>();
        private Map<String, Object> observedInputs = Map.of();
        private DaToolContext observedContext;
        private Path observedWorkspace;
        private String interruptId;

        private PermissionResumeFixture(String scenario) throws Exception {
            sessionId = "permission-" + scenario + "-session";
            childName = "permission-" + scenario + "-child";
            subSessionId = TaskTool.buildSubSessionId(sessionId, childName, List.of(childName));
            context = new DaToolContext(sessionId, "tenant-" + scenario, List.of("kb-1"));
            CheckpointerFactory.setDefaultCheckpointer(new InMemoryCheckpointer());
            SubAgentConfig child = pluginChild(childName, scriptedModel(this::childResponse));
            child.setTools(new ArrayList<>(List.of(newObservedBash())));
            DeepAgentConfig config = parentConfig(child, scriptedParentModel(childName));
            config.setTaskLoopEnabled(true);
            config.setStableSubSessionTypes(List.of(childName));
            config.setPermissions(permissions());
            config.setPermissionHost(DaPermissionHost.create(tempDir, List.of()));
            DaProperties properties = new DaProperties();
            properties.getWorkspace().setRoot(tempDir.toString());
            enrichPluginSubagents(List.of(child), config, properties);
            parent = track(HarnessFactory.createDeepAgent(parentCard(childName + "-parent"), config, null));
            parent.deepConfig().setStableSubSessionTypes(List.of(childName));
            DaAgentFactory.registerPluginTaskTool(parent);
            session = new AgentSession(sessionId, null, parent.getCard(), null, true, null, noOpKvRuntime());
            permissionFixtures.add(this);
        }

        private Map<String, Object> invokeParent() {
            return invokeWithParentContext(Map.of("query", "delegate", "conversation_id", sessionId));
        }

        private Map<String, Object> resume(boolean approved) {
            InteractiveInput answer = new InteractiveInput();
            answer.update(interruptId, Map.of(
                    "approved", approved,
                    "feedback", approved ? "approved-by-user" : "denied-by-user",
                    "auto_confirm", false));
            return invokeWithParentContext(Map.of("query", answer, "conversation_id", sessionId));
        }

        private Map<String, Object> invokeWithParentContext(Map<String, Object> inputs) {
            DaToolContextRegistry.register(context);
            return asMap(parent.getAgent().invoke(inputs, session));
        }

        private void assertInterrupt(Map<String, Object> result) {
            assertThat(result).containsEntry("result_type", "interrupt");
            interruptId = onlyInterruptId(result);
            assertThat(interruptId).isEqualTo("child-bash");
            ToolCallInterruptRequest request = interruptRequest(result);
            assertThat(request.getToolName()).isEqualTo("bash");
            assertThat(request.getToolCallId()).isEqualTo("child-bash");
            assertThat(executions.get()).isZero();
            assertThat(childModelCalls.get()).isEqualTo(1);
            assertThat(childContexts).containsExactly(context);
        }

        private void assertAllowedExecution() {
            assertThat(executions.get()).isEqualTo(1);
            assertThat(observedInputs)
                    .containsEntry(DaToolContextRail.RESERVED_SESSION_KEY, sessionId)
                    .containsEntry(DaToolContextRail.RESERVED_TENANT_KEY, context.tenantId());
            assertThat(observedContext).isEqualTo(context);
            Path expected = tempDir.toAbsolutePath().normalize().resolve(sessionId).normalize();
            assertThat(observedWorkspace).isEqualTo(expected).isNotEqualTo(tempDir.toAbsolutePath().normalize());
            assertSameChildContext();
        }

        private void assertDeniedExecution() {
            assertThat(executions.get()).isZero();
            assertThat(observedInputs).isEmpty();
            assertThat(observedContext).isNull();
            assertThat(observedWorkspace).isNull();
            assertSameChildContext();
        }

        private void assertSameChildContext() {
            assertThat(childModelCalls.get()).isEqualTo(2);
            assertThat(childContexts).containsExactly(context, context);
        }

        private AssistantMessage childResponse(List<BaseMessage> messages) {
            childModelCalls.incrementAndGet();
            childContexts.add(DaToolContextRegistry.resolve(subSessionId).orElseThrow());
            Optional<String> toolContent = lastToolContent(messages);
            if (toolContent.isPresent()) {
                return new AssistantMessage("child-finished:" + toolContent.orElseThrow());
            }
            return AssistantMessage.builder()
                    .content("")
                    .toolCalls(List.of(ToolCall.builder()
                            .id("child-bash")
                            .name("bash")
                            .arguments("{\"command\":\"printf approval\"}")
                            .build()))
                    .finishReason("tool_calls")
                    .build();
        }

        private LocalFunction newObservedBash() {
            toolIds.add("bash");
            ToolCard card = ToolCard.builder()
                    .id("bash")
                    .name("bash")
                    .description("counted plugin tool")
                    .inputParams(Map.of(
                            "type", "object",
                            "properties", Map.of("command", Map.of("type", "string")),
                            "additionalProperties", true))
                    .build();
            return new LocalFunction(card, (LocalFunction.ContextFunction) (inputs, kwargs) -> {
                executions.incrementAndGet();
                observedInputs = new LinkedHashMap<>(inputs);
                observedContext = DaToolContextHolder.get().orElseThrow();
                observedWorkspace = DaSessionWorkspace.effectiveRoot(tempDir);
                return Map.of("result", "executed");
            });
        }

        private void close() {
            DaToolContextRegistry.unregister(subSessionId);
            DaToolContextRegistry.unregister(sessionId);
            DaToolContextHolder.clear();
            CheckpointerFactory.getCheckpointer().release(sessionId);
        }
    }

    @FunctionalInterface
    private interface Script {
        /**
         * 按给定会话消息返回应答。
         *
         * @param messages 会话消息列表
         * @return 应答消息
         */
        AssistantMessage respond(List<BaseMessage> messages);
    }
}

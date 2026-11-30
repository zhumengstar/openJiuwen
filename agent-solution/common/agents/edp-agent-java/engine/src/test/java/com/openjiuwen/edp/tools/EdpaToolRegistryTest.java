/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.agents.reactrails.toolscripts.ToolScriptRail;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.edp.config.ActRuleConfig;
import com.openjiuwen.edp.config.EdpConfig;
import com.openjiuwen.edp.config.EdpaFakeRedisClient;
import com.openjiuwen.edp.config.EdpaRedisAccess;
import com.openjiuwen.edp.enhancer.EdpaAgentEnhancer;
import com.openjiuwen.edp.rail.EdpaEventRail;
import com.openjiuwen.edp.tools.spi.EdpaToolProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.ServiceConfigurationError;

/**
 * Discovery and assembly coverage for {@link EdpaToolRegistry} providers.
 *
 * @since 2026-09-08
 */
class EdpaToolRegistryTest {
    @TempDir
    Path dir;

    // FEAT-053：注册 EdpaEventRail 的用例中，rail 会话状态经统一接口读写，
    // 先注入内存测试替身（存储无本地降级，缺失即 fail-fast）
    @BeforeEach
    void installFakeRedisClient() {
        EdpaRedisAccess.install(new EdpaFakeRedisClient());
    }

    @AfterEach
    void uninstallFakeRedisClient() {
        EdpaRedisAccess.uninstall();
    }

    /**
     * Provider failure outside the former exception whitelist.
     */
    private static final class ProviderFailure extends RuntimeException {
        /**
         * Creates a provider failure without sensitive details.
         */
        private ProviderFailure() {
            super("provider failure");
        }
    }

    /**
     * Provider with a failing name callback.
     */
    public static class RuntimeName extends Calculator {
        /**
         * Fails during name lookup to verify provider isolation.
         *
         * @return never returns
         */
        @Override
        public String toolName() {
            throw new ProviderFailure();
        }
    }

    /**
     * Provider with a failing build callback.
     */
    public static class RuntimeBuild extends Calculator {
        /**
         * Returns the failing tool name.
         *
         * @return failing tool name
         */
        @Override
        public String toolName() {
            return "broken";
        }

        /**
         * Fails during tool construction to verify assembly isolation.
         *
         * @param config agent configuration
         * @return never returns
         */
        @Override
        public Tool build(EdpConfig config) {
            throw new ProviderFailure();
        }
    }

    /**
     * Constructor failures are wrapped by ServiceLoader and skipped.
     */
    public static class RuntimeConstructor extends Calculator {
        /**
         * Fails during ServiceLoader construction.
         */
        public RuntimeConstructor() {
            throw new ProviderFailure();
        }
    }

    /**
     * Valid calculator provider used by discovery tests.
     */
    public static class Calculator implements EdpaToolProvider {
        /**
         * Returns the provider tool name.
         *
         * @return the tool name
         */
        @Override
        public String toolName() {
            return "calculator";
        }

        /**
         * Builds the calculator tool.
         *
         * @param config EDPA configuration
         * @return constructed calculator tool
         */
        @Override
        public Tool build(EdpConfig config) {
            return new LocalFunction(ToolCard.builder().id("calculator").name(toolName())
                    .properties(Map.of("tool_scripts", Map.of("tool_start", "start", "tool_end", "end"))).build(),
                    args -> Map.of("value", 42));
        }
    }

    /**
     * Provider with the same name as {@link Calculator}.
     */
    public static class Duplicate extends Calculator {
    }

    /**
     * Provider that attempts to shadow a built-in tool.
     */
    public static class BuiltinShadow extends Calculator {
        /**
         * Returns the built-in tool name.
         *
         * @return the built-in tool name
         */
        @Override
        public String toolName() {
            return "call_mcp";
        }
    }

    /**
     * Provider whose construction fails.
     */
    public static class Broken extends Calculator {
        /**
         * Fails deliberately to verify discovery isolation.
         */
        public Broken() {
            throw new IllegalStateException("broken");
        }
    }

    /**
     * Provider whose tool construction fails.
     */
    public static class NullTool extends Calculator {
        /**
         * Fails deliberately to verify build isolation.
         *
         * @param config EDPA configuration
         * @return never returns
         */
        @Override
        public Tool build(EdpConfig config) {
            throw new IllegalStateException("missing tool");
        }
    }

    /**
     * Provider returning a card whose name does not match the provider name.
     */
    public static class WrongCard extends Calculator {
        /**
         * Returns a deliberately mismatched tool name.
         *
         * @return a mismatched tool name
         */
        @Override
        public String toolName() {
            return "other";
        }

        /**
         * Builds a deliberately mismatched card.
         *
         * @param config EDPA configuration
         * @return a calculator tool with a mismatched card name
         */
        @Override
        public Tool build(EdpConfig config) {
            return new Calculator().build(config);
        }
    }

    /**
     * Writes a temporary service descriptor for the selected providers.
     *
     * @param providers provider classes
     * @return closeable test class loader
     * @throws IOException when the descriptor cannot be written
     */
    private URLClassLoader loader(Class<?>... providers) throws IOException {
        Path service = dir.resolve("META-INF/services/" + EdpaToolProvider.class.getName());
        Files.createDirectories(service.getParent());
        Files.writeString(service,
                String.join(System.lineSeparator(), java.util.Arrays.stream(providers).map(Class::getName).toList()));
        return new URLClassLoader(new java.net.URL[]{dir.toUri().toURL()}, getClass().getClassLoader());
    }

    /**
     * A failed constructor or name callback leaves the later provider discoverable.
     *
     * @throws IOException when the temporary service descriptor cannot be written
     */
    @Test
    void customDiscoveryFailuresDoNotHideTailProvider() throws IOException {
        try (var loader = loader(RuntimeConstructor.class, RuntimeName.class, Calculator.class)) {
            var providers = EdpaToolRegistry.discoverProviders(loader);
            assertEquals(java.util.Set.of("calculator"), providers.keySet());
            assertTrue(EdpaToolRegistry.build("calculator", null, providers).isPresent());
        }
    }

    /**
     * Assembly skips a failed build and retains a later allowed tool.
     *
     * @throws IOException when the temporary service descriptor cannot be written
     */
    @Test
    void customBuildFailureDoesNotStopAssembly() throws IOException {
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (var loader = loader(RuntimeBuild.class, Calculator.class)) {
            Thread.currentThread().setContextClassLoader(loader);
            ActRuleConfig allowed = new ActRuleConfig();
            allowed.setAllowedTools(List.of("broken", "calculator"));
            List<Tool> tools = EdpaBusinessTools.build(null, allowed);
            assertEquals(List.of("calculator"), tools.stream().map(tool -> tool.getCard().getName()).toList());
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    /**
     * Returned card inspection is part of the provider boundary, but Errors are not.
     */
    @Test
    void cardFailuresAreIsolatedAndErrorsStillPropagate() {
        EdpaToolProvider provider = mock(EdpaToolProvider.class);
        Tool tool = mock(Tool.class);
        when(provider.build(null)).thenReturn(tool);
        when(tool.getCard()).thenThrow(new ProviderFailure());
        Map<String, EdpaToolProvider> providers = Map.of("probe", provider, "calculator", new Calculator());
        assertTrue(EdpaToolRegistry.build("probe", null, providers).isEmpty());
        assertTrue(EdpaToolRegistry.build("calculator", null, providers).isPresent());
        when(provider.build(null)).thenThrow(new ServiceConfigurationError("bad extension"));
        assertTrue(EdpaToolRegistry.build("probe", null, providers).isEmpty());
        AssertionError fatal = new AssertionError("fatal provider failure");
        org.mockito.Mockito.doThrow(fatal).when(provider).build(null);
        assertSame(fatal, assertThrows(AssertionError.class, () -> EdpaToolRegistry.build("probe", null, providers)));
    }

    /**
     * Descriptor failures terminate discovery instead of escaping or retrying forever.
     */
    @Test
    void discoveryStopsWhenClassLoaderCannotAdvance() {
        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            public java.util.Enumeration<java.net.URL> getResources(String name) throws IOException {
                if (name.equals("META-INF/services/" + EdpaToolProvider.class.getName())) {
                    throw new ProviderFailure();
                }
                return super.getResources(name);
            }
        };
        assertTrue(EdpaToolRegistry.discoverProviders(loader).isEmpty());
    }

    @Test
    void discoveryRejectsBrokenBuiltinAndDuplicates() throws Exception {
        try (var loader = loader(Broken.class, BuiltinShadow.class, Calculator.class)) {
            assertEquals(java.util.Set.of("calculator"), EdpaToolRegistry.discoverProviders(loader).keySet());
        }
        try (var loader = loader(Calculator.class, Duplicate.class)) {
            assertTrue(assertThrows(IllegalStateException.class, () -> EdpaToolRegistry.discoverProviders(loader))
                    .getMessage().contains("EDPA-DUPLICATE-TOOL-PROVIDER"));
        }
    }

    @Test
    void defaultAssemblyInstallsOneGenericScriptRail() {
        var rails = EdpaAgentEnhancer.buildBusinessRails(new EdpConfig());
        try {
            assertEquals(1, rails.stream().filter(ToolScriptRail.class::isInstance).count());
            var generic = rails.stream().filter(ToolScriptRail.class::isInstance).findFirst().orElseThrow();
            assertTrue(rails.stream().filter(rail -> !(rail instanceof ToolScriptRail))
                    .allMatch(rail -> rail.getPriority() > generic.getPriority()));
        } finally {
            rails.forEach(rail -> rail.uninit(null));
        }
    }

    @Test
    void invalidBuildsAreSkipped() {
        assertTrue(EdpaToolRegistry.build("calculator", null, Map.of("calculator", new NullTool())).isEmpty());
        assertTrue(EdpaToolRegistry.build("other", null, Map.of("other", new WrongCard())).isEmpty());
    }

    @Test
    void allowedGateDeduplicatesAndCreatesIndependentAssemblyResources() throws Exception {
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (var loader = loader(Calculator.class)) {
            Thread.currentThread().setContextClassLoader(loader);
            ActRuleConfig allowed = new ActRuleConfig();
            allowed.setAllowedTools(List.of("calculator", "calculator", "bash", "todo_create", "unknown", "call_mcp"));
            List<Tool> one = EdpaBusinessTools.build(null, allowed);
            List<Tool> two = EdpaBusinessTools.build(null, allowed);
            assertEquals(List.of("calculator", "call_mcp"), one.stream().map(t -> t.getCard().getName()).toList());
            assertNotSame(one.get(0), two.get(0));
            assertNotSame(one.get(0).getCard(), two.get(0).getCard());
            assertNotEquals(one.get(0).getCard().getId(), two.get(0).getCard().getId());
            assertTrue(one.get(0).getCard().getId().startsWith("edpa-tool:"));
            allowed.setAllowedTools(List.of("bash"));
            assertTrue(EdpaBusinessTools.build(null, allowed).isEmpty());
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Test
    void legacyDualOwnershipIsRejectedBeforeRegistration() {
        Tool legacy = CallMcpTool.build();
        legacy.getCard().setProperties(Map.of("ui_notice", Map.of()));
        assertTrue(assertThrows(IllegalStateException.class,
                () -> EdpaBusinessTools.validateScriptOwnership(List.of(legacy))).getMessage()
                .contains("EDPA-DUAL-SCRIPT"));
    }

    @Test
    void syntheticProviderExecutesWithCardScriptsAndNoLegacyDuplicate() throws Exception {
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        String sid = UUID.randomUUID().toString();
        ReActAgent agent = new ReActAgent(AgentCard.builder().id(sid).name("synthetic-tools").build());
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn(sid);
        List<Map<?, ?>> events = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            OutputSchema frame = assertInstanceOf(OutputSchema.class, invocation.getArgument(0));
            events.add(assertInstanceOf(Map.class, frame.getPayload()));
            return invocation.getMock();
        }).when(session).writeStream(any());
        ToolScriptRail generic = new ToolScriptRail();
        EdpaEventRail legacy = new EdpaEventRail(null);
        try (var loader = loader(Calculator.class)) {
            Thread.currentThread().setContextClassLoader(loader);
            ActRuleConfig allowed = new ActRuleConfig();
            allowed.setAllowedTools(List.of("calculator"));
            List<Tool> tools = EdpaBusinessTools.build(null, allowed);
            assertEquals(1, tools.size());
            Tool tool = tools.get(0);
            agent.getAbilityManager().add(tool.getCard());
            agent.getAbilityManager().registerSessionTool(sid, tool);
            agent.registerRail(legacy);
            agent.registerRail(generic);
            var context = AgentCallbackContext.builder().agent(agent).session(session).build();
            var results = agent.getAbilityManager().execute(context,
                    List.of(ToolCall.builder().id("synthetic-call").name("calculator").arguments("{}").build()),
                    session, true);
            assertEquals(1, results.size());
            assertEquals(Map.of("value", 42), results.get(0).result());
            assertEquals(List.of("tool_start", "tool_end"), events.stream().map(e -> e.get("event")).toList());
            assertEquals(List.of("start", "end"), events.stream().map(e -> e.get("content")).toList());
            assertTrue(events.stream().allMatch(e -> "synthetic-call".equals(e.get("tool_call_id"))));
        } finally {
            agent.unregisterRail(generic);
            agent.unregisterRail(legacy);
            legacy.uninit(Object.class.cast(null));
            Thread.currentThread().setContextClassLoader(previous);
        }
    }
}

package com.openjiuwen.swarm.common.extensions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class ExtensionRuntimeContractTest {
    @Test
    void initializesDependenciesIsolatesFailuresAndShutsDownInReverseOrder() {
        DefaultExtensionRegistry registry = registry();
        List<String> lifecycle = new ArrayList<>();
        BaseExtension dependent = extension("dependent", "1.0.0", Map.of("base", ">=1.0.0"), false, lifecycle);
        BaseExtension base = extension("base", "1.1.0", Map.of(), false, lifecycle);
        BaseExtension broken = extension("broken", "1.0.0", Map.of(), true, lifecycle);
        DefaultExtensionManager manager = new DefaultExtensionManager(registry, getClass().getClassLoader(),
                List.of(ignored -> List.of(dependent, broken, base)));

        manager.loadAllExtensions().join();

        assertThat(lifecycle).containsSubsequence("init:base", "init:dependent");
        assertThat(registry.getExtensions()).extracting(item -> item.getMetadata().getId())
                .containsExactly("base", "dependent");
        assertThat(manager.getFailures()).containsKey("broken");
        assertThat(manager.getLoadReport().byStatus(ExtensionLoadStatus.FAILED))
                .extracting(ExtensionLoadResult::extensionId).containsExactly("broken");

        manager.shutdownAllExtensions().join();
        assertThat(lifecycle).endsWith("stop:dependent", "stop:base");
        assertThat(registry.getExtensions()).isEmpty();
    }

    @Test
    void reportsCyclesMissingDependenciesVersionsAndDuplicateIds() {
        DefaultExtensionRegistry registry = registry();
        List<String> lifecycle = new ArrayList<>();
        BaseExtension a = extension("a", "1", Map.of("b", ""), false, lifecycle);
        BaseExtension b = extension("b", "1", Map.of("a", ""), false, lifecycle);
        BaseExtension missing = extension("missing", "1", Map.of("absent", ""), false, lifecycle);
        BaseExtension mismatch = extension("mismatch", "1", Map.of("base", ">=2"), false, lifecycle);
        BaseExtension base = extension("base", "1", Map.of(), false, lifecycle);
        BaseExtension duplicate1 = extension("duplicate", "1", Map.of(), false, lifecycle);
        BaseExtension duplicate2 = extension("duplicate", "1", Map.of(), false, lifecycle);
        DefaultExtensionManager manager = new DefaultExtensionManager(registry, getClass().getClassLoader(),
                List.of(ignored -> List.of(a, b, missing, mismatch, base, duplicate1, duplicate2)));

        manager.loadAllExtensions().join();

        assertThat(manager.getLoadReport().hasFailures()).isTrue();
        assertThat(registry.getExtensions()).extracting(item -> item.getMetadata().getId())
                .containsExactly("base", "duplicate");
        assertThat(manager.getFailures()).containsKeys("a", "b", "missing", "mismatch", "duplicate");
        manager.shutdownAllExtensions().join();
    }

    @Test
    void registryOrdersHooksAndSupportsLookupAndUnregistration() {
        DefaultExtensionRegistry registry = registry();
        List<String> events = new ArrayList<>();
        BaseExtension second = extension("second", new ArrayList<>());
        BaseExtension first = extension("first", new ArrayList<>());

        assertThatThrownBy(() -> registry.registerExtension(null)).isInstanceOf(IllegalArgumentException.class);
        registry.registerExtension(second);
        registry.registerExtension(first);
        registry.registerExtension(first);
        assertThatThrownBy(() -> registry.registerExtension(extension("first", new ArrayList<>())))
                .isInstanceOf(IllegalStateException.class);
        assertThat(registry.getExtensions()).containsExactly(first, second);
        assertThat(registry.findExtension(BaseExtension.class)).contains(first);
        assertThat(registry.getConfig()).isNotNull();

        HookHandler late = ignored -> completed(events, "late");
        HookHandler early = ignored -> completed(events, "early");
        HookHandler nullable = ignored -> {
            events.add("nullable");
            return null;
        };
        assertThatThrownBy(() -> registry.registerHook("", early, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> registry.registerHook("event", null, 0)).isInstanceOf(IllegalArgumentException.class);
        registry.registerHook("event", late, 10);
        registry.registerHook("event", early, -10);
        registry.registerHook("event", nullable, 0);
        registry.trigger("event", Map.of()).join();
        assertThat(events).containsExactly("early", "nullable", "late");

        registry.unregisterHook("event", nullable);
        registry.unregisterHook("absent", nullable);
        events.clear();
        registry.trigger("event", null).join();
        assertThat(events).containsExactly("early", "late");
        assertThat(registry.unregisterExtension("first")).contains(first);
        assertThat(registry.unregisterExtension("missing")).isEmpty();
    }

    @Test
    void metadataAndMutableHookContextsPreservePythonCompatibleFields() {
        ExtensionMetadata metadata = new ExtensionMetadata();
        assertThatThrownBy(metadata::validate).hasMessageContaining("id");
        metadata.setId("sample");
        assertThatThrownBy(metadata::validate).hasMessageContaining("name");
        metadata.setName("Sample");
        assertThatThrownBy(metadata::validate).hasMessageContaining("version");
        metadata.setVersion("1.0.0");
        metadata.setDescription("description");
        metadata.setAuthor("author");
        metadata.setMinJiuwenswarmVersion("0.2.5");
        metadata.setDependencies(Map.of("base", ">=1"));
        metadata.setConfigSchema(Map.of("type", "object"));
        metadata.validate();
        assertThat(metadata.getId()).isEqualTo("sample");
        assertThat(metadata.getName()).isEqualTo("Sample");
        assertThat(metadata.getVersion()).isEqualTo("1.0.0");
        assertThat(metadata.getDescription()).isEqualTo("description");
        assertThat(metadata.getAuthor()).isEqualTo("author");
        assertThat(metadata.getMinJiuwenswarmVersion()).isEqualTo("0.2.5");
        assertThat(metadata.getDependencies()).containsEntry("base", ">=1");
        assertThat(metadata.getConfigSchema()).containsEntry("type", "object");
        assertThat(metadata).isEqualTo(new ExtensionMetadata("sample", "Other", "1.0.0", "", "", "",
                Map.of(), null));
        assertThat(metadata.hashCode()).isEqualTo(new ExtensionMetadata("sample", "Other", "1.0.0", "", "",
                "", Map.of(), null).hashCode());
        metadata.setDependencies(null);
        metadata.setConfigSchema(null);
        assertThat(metadata.getDependencies()).isEmpty();
        assertThat(metadata.getConfigSchema()).isNull();
        assertThat(new ExtensionMetadata("legacy", "1", "description").getId()).isEqualTo("legacy");

        AgentServerChatHookContext chat = new AgentServerChatHookContext("r", "web", "s", "chat.send",
                Map.of("query", "hello"));
        assertThat(chat.getRequestId()).isEqualTo("r");
        assertThat(chat.getChannelId()).isEqualTo("web");
        assertThat(chat.getSessionId()).isEqualTo("s");
        assertThat(chat.getReqMethod()).isEqualTo("chat.send");
        assertThat(chat.getParams()).containsEntry("query", "hello");
        chat.setRequestId("r2");
        chat.setChannelId("tui");
        chat.setSessionId("s2");
        chat.setReqMethod("chat.cancel");
        chat.setParams(null);
        assertThat(chat.getRequestId()).isEqualTo("r2");
        assertThat(chat.getChannelId()).isEqualTo("tui");
        assertThat(chat.getSessionId()).isEqualTo("s2");
        assertThat(chat.getReqMethod()).isEqualTo("chat.cancel");
        assertThat(chat.getParams()).isEmpty();

        MemoryHookContext memory = new MemoryHookContext();
        memory.setSessionId("s");
        memory.setRequestId("r");
        memory.setChannelId("web");
        memory.setAgentName("agent");
        memory.setWorkspaceDir("/work");
        memory.setAssistantMessage("answer");
        memory.setExtra(Map.of("key", "value"));
        memory.setMemoryBlocks(List.of("block"));
        memory.setMetadata(Map.of("source", "test"));
        assertThat(memory.getSessionId()).isEqualTo("s");
        assertThat(memory.getRequestId()).isEqualTo("r");
        assertThat(memory.getChannelId()).isEqualTo("web");
        assertThat(memory.getAgentName()).isEqualTo("agent");
        assertThat(memory.getWorkspaceDir()).isEqualTo("/work");
        assertThat(memory.getAssistantMessage()).isEqualTo("answer");
        assertThat(memory.getExtra()).containsEntry("key", "value");
        assertThat(memory.getMemoryBlocks()).containsExactly("block");
        assertThat(memory.getMetadata()).containsEntry("source", "test");
        memory.setExtra(null);
        memory.setMemoryBlocks(null);
        memory.setMetadata(null);
        assertThat(memory.getExtra()).isEmpty();
        assertThat(memory.getMemoryBlocks()).isEmpty();
        assertThat(memory.getMetadata()).isEmpty();

        SystemPromptHookContext prompt = new SystemPromptHookContext();
        prompt.setHomeDir("/home");
        prompt.setSkillDir("/skills");
        assertThat(prompt.getHomeDir()).isEqualTo("/home");
        assertThat(prompt.getSkillDir()).isEqualTo("/skills");
    }

    @Test
    void baseExtensionDefaultsCompleteAndCloseDelegatesToShutdown() {
        AtomicInteger shutdowns = new AtomicInteger();
        BaseExtension extension = new BaseExtension() {
            @Override public ExtensionMetadata getMetadata() {
                return new ExtensionMetadata("default", "default", "1", "", "", "", Map.of(), null);
            }
            @Override public CompletableFuture<Void> shutdown() {
                shutdowns.incrementAndGet();
                return CompletableFuture.completedFuture(null);
            }
        };
        extension.initialize(registry().getConfig()).join();
        extension.close();
        assertThat(shutdowns).hasValue(1);
    }

    private DefaultExtensionRegistry registry() {
        return new DefaultExtensionRegistry(new ExtensionConfig(Map.of(), LoggerFactory.getLogger(getClass())));
    }

    private static CompletableFuture<Void> completed(List<String> events, String event) {
        events.add(event);
        return CompletableFuture.completedFuture(null);
    }

    private static BaseExtension extension(String id, List<String> lifecycle) {
        return extension(id, "1.0.0", Map.of(), false, lifecycle);
    }

    private static BaseExtension extension(String id, String version, Map<String, String> dependencies,
            boolean failInitialize, List<String> lifecycle) {
        return new BaseExtension() {
            private final ExtensionMetadata metadata = new ExtensionMetadata(
                    id, id, version, "", "test", "0.2.5", dependencies, null);
            @Override public ExtensionMetadata getMetadata() { return metadata; }
            @Override public CompletableFuture<Void> initialize(ExtensionConfig config) {
                lifecycle.add("init:" + id);
                if (failInitialize) return CompletableFuture.failedFuture(new IllegalStateException("expected"));
                return CompletableFuture.completedFuture(null);
            }
            @Override public CompletableFuture<Void> shutdown() {
                lifecycle.add("stop:" + id);
                return CompletableFuture.completedFuture(null);
            }
        };
    }
}

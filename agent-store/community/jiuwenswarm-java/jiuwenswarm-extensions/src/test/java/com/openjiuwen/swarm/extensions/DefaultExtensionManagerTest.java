package com.openjiuwen.swarm.extensions;

import com.openjiuwen.swarm.common.extensions.BaseExtension;
import com.openjiuwen.swarm.common.extensions.DefaultExtensionManager;
import com.openjiuwen.swarm.common.extensions.DefaultExtensionRegistry;
import com.openjiuwen.swarm.common.extensions.ExtensionConfig;
import com.openjiuwen.swarm.common.extensions.ExtensionMetadata;
import com.openjiuwen.swarm.common.extensions.ExtensionProvider;
import com.openjiuwen.swarm.extensions.agentos.router.AgentOsExtensionProvider;
import com.openjiuwen.swarm.extensions.yuanrong.YuanrongExtensionProvider;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultExtensionManagerTest {
    @Test
    void publishesBuiltInProvidersThroughServiceLoader() {
        assertThat(ServiceLoader.load(ExtensionProvider.class).stream().map(ServiceLoader.Provider::type))
                .contains(AgentOsExtensionProvider.class, YuanrongExtensionProvider.class);
    }

    @Test
    void initializesInProviderOrderAndShutsDownInReverse() {
        var registry = new DefaultExtensionRegistry(new ExtensionConfig(
                Map.of(), LoggerFactory.getLogger(getClass())));
        List<String> lifecycle = new ArrayList<>();
        BaseExtension first = extension("first", lifecycle);
        BaseExtension second = extension("second", lifecycle);
        var manager = new DefaultExtensionManager(registry, getClass().getClassLoader(),
                List.of(ignored -> List.of(first, second)));

        manager.loadAllExtensions().join();
        manager.shutdownAllExtensions().join();

        assertThat(lifecycle).containsExactly("init:first", "init:second", "stop:second", "stop:first");
        assertThat(registry.getExtensions()).isEmpty();
    }

    @Test
    void ordersDependenciesAndIsolatesUnrelatedFailures() {
        var registry = new DefaultExtensionRegistry(new ExtensionConfig(
                Map.of(), LoggerFactory.getLogger(getClass())));
        List<String> lifecycle = new ArrayList<>();
        BaseExtension dependent = extension("dependent", "1.0.0", Map.of("base", ">=1.0.0"), false, lifecycle);
        BaseExtension base = extension("base", "1.1.0", Map.of(), false, lifecycle);
        BaseExtension broken = extension("broken", "1.0.0", Map.of(), true, lifecycle);
        var manager = new DefaultExtensionManager(registry, getClass().getClassLoader(),
                List.of(ignored -> List.of(dependent, broken, base)));

        manager.loadAllExtensions().join();

        assertThat(lifecycle).containsSubsequence("init:base", "init:dependent");
        assertThat(registry.getExtensions()).extracting(item -> item.getMetadata().getId())
                .containsExactly("base", "dependent");
        assertThat(manager.getLoadReport().byStatus(
                com.openjiuwen.swarm.common.extensions.ExtensionLoadStatus.FAILED))
                .extracting(item -> item.extensionId()).contains("broken");
    }

    @Test
    void reportsCyclesVersionMismatchAndDuplicateIdsWithoutLoadingThem() {
        var registry = new DefaultExtensionRegistry(new ExtensionConfig(
                Map.of(), LoggerFactory.getLogger(getClass())));
        List<String> lifecycle = new ArrayList<>();
        BaseExtension a = extension("a", "1", Map.of("b", ""), false, lifecycle);
        BaseExtension b = extension("b", "1", Map.of("a", ""), false, lifecycle);
        BaseExtension mismatch = extension("mismatch", "1", Map.of("missing", ">=2"), false, lifecycle);
        BaseExtension duplicate1 = extension("duplicate", "1", Map.of(), false, lifecycle);
        BaseExtension duplicate2 = extension("duplicate", "1", Map.of(), false, lifecycle);
        var manager = new DefaultExtensionManager(registry, getClass().getClassLoader(),
                List.of(ignored -> List.of(a, b, mismatch, duplicate1, duplicate2)));

        manager.loadAllExtensions().join();

        assertThat(manager.getLoadReport().hasFailures()).isTrue();
        assertThat(registry.getExtensions()).extracting(item -> item.getMetadata().getId())
                .containsExactly("duplicate");
        assertThat(manager.getFailures()).containsKeys("a", "b", "mismatch", "duplicate");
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

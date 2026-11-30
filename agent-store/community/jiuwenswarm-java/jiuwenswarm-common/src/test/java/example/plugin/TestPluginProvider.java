package example.plugin;

import com.openjiuwen.swarm.common.extensions.BaseExtension;
import com.openjiuwen.swarm.common.extensions.ExtensionConfig;
import com.openjiuwen.swarm.common.extensions.ExtensionMetadata;
import com.openjiuwen.swarm.common.extensions.ExtensionProvider;
import com.openjiuwen.swarm.common.extensions.ExtensionRegistry;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

public final class TestPluginProvider implements ExtensionProvider {
    @Override
    public Collection<? extends BaseExtension> createExtensions(ExtensionRegistry registry) {
        return java.util.List.of(new TestPluginExtension());
    }

    public static final class TestPluginExtension implements BaseExtension {
        private static final ExtensionMetadata METADATA = new ExtensionMetadata(
                "test-plugin", "Test Plugin", "1.2.3", "", "test", "0.2.5",
                Map.of(), Map.of("type", "object", "required", java.util.List.of("enabled"),
                        "properties", Map.of("enabled", Map.of("type", "boolean")),
                        "additionalProperties", false));

        @Override public ExtensionMetadata getMetadata() { return METADATA; }
        @Override public CompletableFuture<Void> initialize(ExtensionConfig config) {
            return CompletableFuture.completedFuture(null);
        }
    }
}

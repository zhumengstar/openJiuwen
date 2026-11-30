package com.openjiuwen.swarm.extensions;

import com.openjiuwen.swarm.common.extensions.DefaultExtensionRegistry;

import com.openjiuwen.swarm.common.extensions.ExtensionConfig;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultExtensionRegistryTest {
    @Test
    void triggersHooksByPriorityThenRegistrationOrder() {
        var registry = new DefaultExtensionRegistry(new ExtensionConfig(
                Map.of(), LoggerFactory.getLogger(getClass())));
        List<String> calls = new ArrayList<>();
        registry.registerHook("gateway:test", context -> {
            calls.add("normal-1");
            return CompletableFuture.completedFuture(null);
        }, 100);
        registry.registerHook("gateway:test", context -> {
            calls.add("first");
            return CompletableFuture.completedFuture(null);
        }, 10);
        registry.registerHook("gateway:test", context -> {
            calls.add("normal-2");
            return CompletableFuture.completedFuture(null);
        }, 100);

        registry.trigger("gateway:test", Map.of()).join();

        assertThat(calls).containsExactly("first", "normal-1", "normal-2");
    }
}

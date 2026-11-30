package com.openjiuwen.swarm.plugin.cordis.plugin.include;

import com.openjiuwen.swarm.plugin.cordis.core.Context;
import com.openjiuwen.swarm.plugin.cordis.core.Fiber;
import com.openjiuwen.swarm.plugin.cordis.plugin.loader.Loader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Fourth-round: Include must load as a Class plugin with its static inject honored.
 */
class IncludeClassLoadTest {
    @TempDir
    Path tmp;

    @Test
    void loadsAsClassPluginWithInject() throws Exception {
        Path cfg = tmp.resolve("cordis.yaml");
        Files.writeString(cfg, "- id: 1\n  name: cordis:noop\n");
        Context root = new Context();
        Loader loader = new Loader(root, new Loader.Config(null));
        root.plugin(loader, null).await();
        loader.builtins.put("noop", new com.openjiuwen.swarm.plugin.cordis.plugin.loader.MockLoader.NoopPlugin());

        // Class-form load: registry reads static `inject = ['loader']`
        Fiber fiber = root.registry().plugin(Include.class,
                java.util.Map.of("path", cfg.toString()), root);
        fiber.await().join();
        org.assertj.core.api.Assertions.assertThat(fiber.state)
                .isEqualTo(com.openjiuwen.swarm.plugin.cordis.core.FiberState.ACTIVE);
        System.out.println("[c4] include fiber state=" + fiber.state
                + " inject=" + fiber.inject.keySet());
        fiber.dispose.get().join();
    }
}

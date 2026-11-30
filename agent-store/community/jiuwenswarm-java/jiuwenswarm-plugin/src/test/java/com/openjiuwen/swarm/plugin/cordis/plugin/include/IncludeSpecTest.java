package com.openjiuwen.swarm.plugin.cordis.plugin.include;

import com.openjiuwen.swarm.plugin.cordis.core.Context;
import com.openjiuwen.swarm.plugin.cordis.plugin.loader.EntryOptions;
import com.openjiuwen.swarm.plugin.cordis.plugin.loader.Loader;
import com.openjiuwen.swarm.plugin.cordis.plugin.loader.MockLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Smoke tests for {@link Include}: YAML file bootstrap, initial-file
 * creation when missing, and refresh-after-edit. Loader semantics
 * (root.update) are covered by the loader tests; here we verify the
 * file-backed tree wiring.
 */
class IncludeSpecTest {

    @TempDir
    Path tmp;

    private static EntryOptions entry(String id, String name) {
        return new EntryOptions(id, name);
    }

    /**
     * bin.js-style bootstrap: install the Loader service on a fresh root.
     */
    private static Context bootWithLoader() {
        Context fresh = new com.openjiuwen.swarm.plugin.cordis.core.Context();
        Loader loader = new Loader(fresh, new Loader.Config(null));
        fresh.plugin(loader, null).await();
        // Register resolvable noop builtins so YAML rows like `name: mock-a`
        // import (the TS tests load real resolvable plugins too).
        loader.builtins.put("mock-a", new MockLoader.NoopPlugin());
        loader.builtins.put("mock-b", new MockLoader.NoopPlugin());
        loader.builtins.put("mock-z", new MockLoader.NoopPlugin());
        return fresh;
    }


    @Test
    void bootsFromYamlFile() throws Exception {
        Path cfg = tmp.resolve("cordis.yaml");
        Files.writeString(cfg, "- id: 1\n  name: mock-a\n- id: 2\n  name: mock-b\n");

        Context root = bootWithLoader();
        Include include = new Include(root, new Include.Config(cfg.toString()));
        // EntryTree super constructor requires a fiber entry context — using the
        // root fiber is fine for the file I/O paths under test.
        include.initTree().join();

        assertThat(include.root.data).hasSize(2);
        assertThat(include.root.data.get(0).name).isEqualTo("mock-a");
        assertThat(include.root.data.get(1).name).isEqualTo("mock-b");
        include.stop().join();
    }

    @Test
    void createsInitialFileWhenMissing() throws Exception {
        Path cfg = tmp.resolve("initial.yaml");
        Context root = bootWithLoader();
        Include.Config config = new Include.Config(cfg.toString());
        List<EntryOptions> initial = new ArrayList<>();
        initial.add(entry("1", "mock-a"));
        config.initial = initial;

        Include include = new Include(root, config);
        assertThat(cfg).doesNotExist();
        include.initTree().join();
        assertThat(cfg).exists();
        assertThat(include.root.data).hasSize(1);
        assertThat(include.root.data.get(0).name).isEqualTo("mock-a");
        include.stop().join();
    }

    @Test
    void rejectsUnsupportedExtension() {
        Context root = bootWithLoader();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> new Include(root, new Include.Config(tmp.resolve("cfg.txt").toString())))
                .hasMessageContaining("not supported");
    }

    @Test
    void writePersistsRootData() throws Exception {
        Path cfg = tmp.resolve("write.yaml");
        Files.writeString(cfg, "- id: 1\n  name: mock-a\n");
        Context root = bootWithLoader();
        Include include = new Include(root, new Include.Config(cfg.toString()));
        include.initTree().join();

        // mutate the tree through the group's update path (TS: root.update(data)),
        // then write
        EntryOptions added = entry("9", "mock-z");
        include.root.update(java.util.Arrays.asList(
                include.root.data.get(0), added)).join();
        include.write();
        include.flushWrite().join();
        include.stop().join();

        String out = Files.readString(cfg);
        assertThat(out).contains("mock-z");
    }
}

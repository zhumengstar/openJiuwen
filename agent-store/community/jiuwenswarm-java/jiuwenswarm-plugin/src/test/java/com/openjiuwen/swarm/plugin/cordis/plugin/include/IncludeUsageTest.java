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
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Usage walkthrough for {@code com.openjiuwen.swarm.plugin.cordis.plugin.include}. Read top-to-bottom
 * to learn how to:
 *
 * <ul>
 *   <li>bootstrap an Include plugin on a Loader and read a YAML config;</li>
 *   <li>seed a missing file from {@code config.initial};</li>
 *   <li>apply runtime patches to merge extra entries into an existing tree;</li>
 *   <li>refresh after editing the YAML file on disk;</li>
 *   <li>handle JSON files (alternative extension);</li>
 *   <li>reject unsupported file extensions.</li>
 * </ul>
 */
class IncludeUsageTest {

    @TempDir
    Path tmp;

    // ───────────────────────────────────────────────────────────────
    // 1. Bootstrap Include and read a YAML config
    // ───────────────────────────────────────────────────────────────

    private static EntryOptions entry(String id, String name,
                                      Object config, boolean disabled) {
        com.openjiuwen.swarm.plugin.cordis.plugin.loader.EntryOptions o = new com.openjiuwen.swarm.plugin.cordis.plugin.loader.EntryOptions(id, name);
        o.config = config;
        if (disabled) o.disabled = true;
        return o;
    }

    // ───────────────────────────────────────────────────────────────
    // 2. Seed a missing config file from `initial`
    // ───────────────────────────────────────────────────────────────

    @Test
    void bootstrapAndReadYamlConfig() throws Exception {
        Path cfg = tmp.resolve("cordis.yaml");
        Files.writeString(cfg, """
                - id: a
                  name: plugin-a
                - id: b
                  name: plugin-b
                """);

        Context root = new Context();
        Loader loader = new Loader(root, null);
        root.plugin(loader, null).await();
        loader.builtins.put("plugin-a", new MockLoader.NoopPlugin());
        loader.builtins.put("plugin-b", new MockLoader.NoopPlugin());

        Include include = new Include(root, new Include.Config(cfg.toString()));
        include.initTree().get();

        // the include's root group now has both entries
        assertThat(include.root.data).hasSize(2);
        assertThat(include.root.data.get(0).id).isEqualTo("a");
        assertThat(include.root.data.get(1).id).isEqualTo("b");

        include.stop().get();
    }

    // ───────────────────────────────────────────────────────────────
    // 3. Apply runtime patches
    // ───────────────────────────────────────────────────────────────

    @Test
    void missingFileSeededFromInitial() throws Exception {
        Path cfg = tmp.resolve("initial.yaml");
        assertThat(cfg).doesNotExist();

        Context root = new Context();
        Loader loader = new Loader(root, null);
        root.plugin(loader, null).await();
        loader.builtins.put("seeded", new MockLoader.NoopPlugin());

        Include.Config config = new Include.Config(cfg.toString());
        config.initial = new ArrayList<>();
        config.initial.add(entry("1", "seeded", null, false));

        Include include = new Include(root, config);
        include.initTree().get();

        // the file was created on disk
        assertThat(cfg).exists();
        // the initial list was loaded as the entry list
        assertThat(include.root.data).hasSize(1);
        assertThat(include.root.data.get(0).name).isEqualTo("seeded");

        include.stop().get();
    }

    // ───────────────────────────────────────────────────────────────
    // 4. Refresh after editing the file
    // ───────────────────────────────────────────────────────────────

    @Test
    void patchesAreMergedAtApplyTime() throws Exception {
        Path cfg = tmp.resolve("patch.yaml");
        Files.writeString(cfg, """
                - id: base
                  name: base
                """);

        Context root = new Context();
        Loader loader = new Loader(root, null);
        root.plugin(loader, null).await();
        loader.builtins.put("base", new MockLoader.NoopPlugin());
        loader.builtins.put("added", new MockLoader.NoopPlugin());
        loader.builtins.put("cordis:patched", new MockLoader.NoopPlugin());

        Include.Config config = new Include.Config(cfg.toString());
        // patches are applied at load time
        EntryPatches.PatchOptions insert = new EntryPatches.PatchOptions();
        insert.insert = new ArrayList<>();
        insert.insert.add(entry("p1", "added", null, false));
        EntryPatches.PatchOptions override = new EntryPatches.PatchOptions();
        override.id = "base";
        override.config = java.util.Map.of("tuned", true);
        config.patches = Arrays.asList(insert, override);

        Include include = new Include(root, config);
        include.initTree().get();

        // the patch inserted a new entry and overrode base's config
        assertThat(include.root.data.size()).isGreaterThanOrEqualTo(2);
        assertThat(include.root.data.stream().anyMatch(e -> "p1".equals(e.id))).isTrue();
        EntryOptions baseEntry = include.root.data.stream()
                .filter(e -> "base".equals(e.id)).findFirst().orElseThrow();
        assertThat(baseEntry.config).isNotNull();

        include.stop().get();
    }

    // ───────────────────────────────────────────────────────────────
    // 5. JSON files (alternative extension)
    // ───────────────────────────────────────────────────────────────

    @Test
    void refreshPicksUpFileEdits() throws Exception {
        Path cfg = tmp.resolve("refresh.yaml");
        Files.writeString(cfg, """
                - id: first
                  name: first
                """);

        Context root = new Context();
        Loader loader = new Loader(root, null);
        root.plugin(loader, null).await();
        loader.builtins.put("first", new MockLoader.NoopPlugin());
        loader.builtins.put("second", new MockLoader.NoopPlugin());

        Include include = new Include(root, new Include.Config(cfg.toString()));
        include.initTree().get();
        assertThat(include.root.data).hasSize(1);
        assertThat(include.root.data.get(0).name).isEqualTo("first");

        // edit the file on disk
        Files.writeString(cfg, """
                - id: first
                  name: first
                - id: second
                  name: second
                """);
        include.refresh().get();

        // refresh sees the new entry
        assertThat(include.root.data).hasSize(2);
        assertThat(include.root.data.stream().anyMatch(e -> "second".equals(e.id))).isTrue();

        include.stop().get();
    }

    // ───────────────────────────────────────────────────────────────
    // 6. Unsupported extension throws on construction
    // ───────────────────────────────────────────────────────────────

    @Test
    void supportsJsonExtension() throws Exception {
        Path cfg = tmp.resolve("config.json");
        Files.writeString(cfg, "[{\"id\":\"j1\",\"name\":\"j\"}]");

        Context root = new Context();
        Loader loader = new Loader(root, null);
        root.plugin(loader, null).await();
        loader.builtins.put("j", new MockLoader.NoopPlugin());

        Include include = new Include(root, new Include.Config(cfg.toString()));
        include.initTree().get();

        assertThat(include.root.data).hasSize(1);
        assertThat(include.root.data.get(0).id).isEqualTo("j1");

        include.stop().get();
    }

    // ───────────────────────────────────────────────────────────────
    // 7. Write-back: a runtime edit persists to the config file
    // ───────────────────────────────────────────────────────────────

    @Test
    void unsupportedExtensionRejected() {
        Path cfg = tmp.resolve("plain.txt");
        Context root = new Context();
        Loader loader = new Loader(root, null);
        root.plugin(loader, null).await();

        // Include's constructor throws when the extension is neither
        // .json / .yaml / .yml — caught here at build time, not at first use.
        assertThatThrownBy(() -> new Include(root, new Include.Config(cfg.toString())))
                .hasMessageContaining("not supported");
    }

    // ───────────────────────────────────────────────────────────────
    // helpers
    // ───────────────────────────────────────────────────────────────

    @Test
    void includeTracksLatestSerializedState() throws Exception {
        Path cfg = tmp.resolve("wb.yaml");
        Files.writeString(cfg, """
                - id: a
                  name: a
                """);

        Context root = new Context();
        Loader loader = new Loader(root, null);
        root.plugin(loader, null).await();
        loader.builtins.put("a", new MockLoader.NoopPlugin());

        Include include = new Include(root, new Include.Config(cfg.toString()));
        include.initTree().get();
        assertThat(include.content).contains("id: a");

        // Adding an entry to the root group's data list; calling write()
        // updates the cached serialized representation so a later flush can
        // write it without recomputing.
        include.root.data.add(entry("b", "a", null, false));
        include.write();
        // flushWrite runs the writer (debounced via ScheduledExecutorService).
        // We give the executor a brief moment to drain, then verify the
        // in-memory content matches the new tree.
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {
            }
        }).get();
        include.flushWrite().get();

        assertThat(include.content).contains("id: b");
        include.stop().get();
    }
}

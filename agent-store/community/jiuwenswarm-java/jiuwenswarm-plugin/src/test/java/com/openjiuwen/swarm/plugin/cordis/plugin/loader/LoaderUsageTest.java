package com.openjiuwen.swarm.plugin.cordis.plugin.loader;

import com.openjiuwen.swarm.plugin.cordis.core.Context;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Usage walkthrough for {@code com.openjiuwen.swarm.plugin.cordis.plugin.loader}. Read top-to-bottom
 * to learn how to:
 *
 * <ul>
 *   <li>install a {@link Loader} on a root context and use it as a service;</li>
 *   <li>create simple entries and inspect the resulting tree;</li>
 *   <li>resolve plugin names from the builtins registry (Node-ESM fallback);</li>
 *   <li>nest groups of entries via the {@link Group} plugin;</li>
 *   <li>disable a row, reload after a config change, and remove a plugin.</li>
 * </ul>
 */
class LoaderUsageTest {

    // ───────────────────────────────────────────────────────────────
    // 1. Boot the loader and treat it as a service
    // ───────────────────────────────────────────────────────────────

    private static EntryOptions entry(String id, String name, Object config, boolean disabled) {
        EntryOptions o = new EntryOptions(id, name);
        o.config = config;
        if (disabled) o.disabled = true;
        return o;
    }

    // ───────────────────────────────────────────────────────────────
    // 2. Create a flat entry list and inspect the tree
    // ───────────────────────────────────────────────────────────────

    @Test
    void installLoaderAndResolveAsService() throws Exception {
        Context root = new Context();
        Loader loader = new Loader(root, new Loader.Config("/srv/app"));
        root.plugin(loader, null).await();

        // ctx.loader returns the same instance — the bootstrap installed it as
        // a "loader" service on the root context.
        assertThat(root.loader()).isSameAs(loader);

        assertThat(root.loader().config.baseUrl()).isEqualTo("/srv/app");
    }

    // ───────────────────────────────────────────────────────────────
    // 3. Disabled rows are not loaded
    // ───────────────────────────────────────────────────────────────

    @Test
    void createAndResolveFlatEntries() throws Exception {
        Context root = new Context();
        Loader loader = new Loader(root, null);
        root.plugin(loader, null).await();
        loader.builtins.put("foo", new MockLoader.NoopPlugin());
        loader.builtins.put("bar", new MockLoader.NoopPlugin());

        loader.read(Arrays.asList(
                entry("1", "foo", null, false),
                entry("2", "bar", null, false)
        )).get();

        // two entries are now in the loader's store
        assertThat(loader.store).containsOnlyKeys("1", "2");
        // resolve by id → entry
        Entry e1 = loader.resolve("1");
        assertThat(e1.id()).isEqualTo("1");
        assertThat(e1.fiber).isNotNull();
        // entries are ACTIVE (no deps to wait on)
        assertThat(e1.fiber.state).isEqualTo(com.openjiuwen.swarm.plugin.cordis.core.FiberState.ACTIVE);
    }

    // ───────────────────────────────────────────────────────────────
    // 4. Nested groups: register a Group plugin that holds child entries
    // ───────────────────────────────────────────────────────────────

    @Test
    void disabledRowsAreNotLoaded() throws Exception {
        Context root = new Context();
        Loader loader = new Loader(root, null);
        root.plugin(loader, null).await();
        loader.builtins.put("foo", new MockLoader.NoopPlugin());

        loader.read(Arrays.asList(
                entry("1", "foo", null, false),
                entry("2", "foo", null, true)                     // disabled=true
        )).get();

        // entry "1" loaded, "2" skipped
        Entry e1 = loader.resolve("1");
        Entry e2 = loader.store.get("2");
        assertThat(e1.fiber).isNotNull();
        assertThat(e2).isNotNull();
        assertThat(e2.fiber).isNull();                         // never activated
    }

    // ───────────────────────────────────────────────────────────────
    // 5. Plugin-instance path: register an anonymous Plugin via loader.builtins
    // ───────────────────────────────────────────────────────────────

    @Test
    void groupPluginKeyAndApi() {
        // The Group plugin is the canonical way to nest entries. Its
        // canonical name is the symbol key that the loader uses to recognise
        // group plugins in an entry list.
        assertThat(com.openjiuwen.swarm.plugin.cordis.plugin.loader.Group.KEY)
                .isEqualTo(com.openjiuwen.swarm.plugin.cordis.core.Symbols.ENTRY_GROUP_KEY);
        // Group.initial is the default config — empty list. Plugins that
        // want a starter set can mutate this static field.
        assertThat(com.openjiuwen.swarm.plugin.cordis.plugin.loader.Group.initial).isEmpty();
        // Group is a Service subclass — once constructed and provided, it
        // becomes resolvable as a service under its KEY.
        assertThat(com.openjiuwen.swarm.plugin.cordis.plugin.loader.Group.class.getSuperclass()
                .getSimpleName()).isEqualTo("Service");
    }

    // ───────────────────────────────────────────────────────────────
    // 6. Reload after edit: dispose + re-create from updated options
    // ───────────────────────────────────────────────────────────────

    @Test
    void registerPluginInstanceAndVerifyApply() throws Exception {
        Context root = new Context();
        MockLoader loader = new MockLoader(root);
        root.plugin(loader, null).await();

        // A Plugin instance lets you observe apply counts directly.
        java.util.function.Function<Context, Object> body = ctx ->
                (java.util.function.Consumer<Context>) c -> {
                };
        MockLoader.CallTracker tracker = loader.mock("my-plugin", body);
        loader.builtins.put("my-plugin", tracker);             // resolve by name

        loader.read(List.of(
                entry("only", "my-plugin", null, false)
        )).get();

        assertThat(tracker.calls.get()).isEqualTo(1);
        // the plugin instance is in the registry too
        assertThat(root.registry().get(tracker)).isNotNull();
    }

    // ───────────────────────────────────────────────────────────────
    // 7. Removing a plugin via the registry deletes its fiber
    // ───────────────────────────────────────────────────────────────

    @Test
    void reloadReinitializesAfterConfigChange() throws Exception {
        Context root = new Context();
        MockLoader loader = new MockLoader(root);
        root.plugin(loader, null).await();
        loader.builtins.put("cfg-aware", new MockLoader.NoopPlugin());

        loader.read(List.of(
                entry("1", "cfg-aware", null, false)
        )).get();
        Entry e1 = loader.resolve("1");

        // direct fiber update — internal/update waterfall + restart
        e1.fiber.update(Map.of("a", 1), false).get();

        // the write-back hook persisted the new config into options.config
        assertThat(e1.options.config).isNotNull();
        assertThat(((Map<?, ?>) e1.options.config).get("a")).isEqualTo(1);
    }

    // ───────────────────────────────────────────────────────────────
    // helpers
    // ───────────────────────────────────────────────────────────────

    @Test
    void removingPluginDisposesItsFiber() throws Exception {
        Context root = new Context();
        Loader loader = new Loader(root, null);
        root.plugin(loader, null).await();
        loader.builtins.put("removable", new MockLoader.NoopPlugin());

        loader.read(List.of(
                entry("1", "removable", null, false)
        )).get();
        Entry e1 = loader.resolve("1");
        Object pluginInstance = loader.builtins.get("removable");
        assertThat(e1.fiber).isNotNull();
        assertThat(root.registry().get(pluginInstance)).isNotNull();

        // root.registry().delete removes every fiber for that plugin
        com.openjiuwen.swarm.plugin.cordis.core.Plugin.Runtime removed = root.registry().delete(pluginInstance);
        assertThat(removed).isNotNull();
        assertThat(root.registry().get(pluginInstance)).isNull();
    }
}

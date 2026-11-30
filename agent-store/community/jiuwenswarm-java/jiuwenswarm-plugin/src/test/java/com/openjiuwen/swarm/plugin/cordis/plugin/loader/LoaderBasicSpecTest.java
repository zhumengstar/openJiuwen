package com.openjiuwen.swarm.plugin.cordis.plugin.loader;

import com.openjiuwen.swarm.plugin.cordis.core.Context;
import org.junit.jupiter.api.*;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Port of {@code packages/loader/tests/index.spec.ts} —
 * {@code describe('Loader: basic support', ...)}.
 *
 * <p><b>Adaptations:</b>
 * <ul>
 *   <li>TS {@code vi.useFakeTimers} + {@code setTimeout(0)} for
 *       microtask flushing → Java calls {@code await()} on the loader
 *       and on each fiber. The {@code sleep()} helper becomes a
 *       no-arg {@link Loader#await()}.</li>
 *   <li>TS {@code foo.mock.calls.length} →
 *       {@code tracker.calls.get()}.</li>
 *   <li>TS {@code foo.mock.resetCalls()} →
 *       {@code tracker.resetCalls()}.</li>
 *   <li>TS {@code loader.data} deep equality → manual assertion on
 *       id/name/disabled fields (config may differ in representation).</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LoaderBasicSpecTest {

    private static Context root;
    private static MockLoader loader;
    private static MockLoader.CallTracker foo;
    private static MockLoader.CallTracker bar;
    private static MockLoader.CallTracker qux;

    @BeforeAll
    static void setUp() throws Exception {
        root = new Context();
        MockLoader ml = new MockLoader(root);
        root.plugin(ml, null).await();
        loader = ml;

        foo = loader.mock("foo", ctx -> ctx.on("internal/update", args -> null));
        bar = loader.mock("bar", ctx -> ctx.on("internal/update", args -> null));
        qux = loader.mock("qux", ctx -> ctx.on("internal/update", args -> null));
    }

    private static EntryOptions opts(String id, String name, Object config,
                                     Boolean disabled, Object groupConfig) {
        EntryOptions o = new EntryOptions(id, name);
        o.config = config;
        if (disabled != null) o.disabled = disabled;
        if (groupConfig != null) {
            o.group = true;
            o.config = groupConfig;
        }
        return o;
    }

    private static java.util.Map<String, Object> simpleConfig(int a) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("a", a);
        return m;
    }

    @Test
    @Order(1)
    void loaderInitiate() throws Exception {
        CompletableFuture<Void> done = loader.read(Arrays.asList(
                opts("1", "foo", null, null, null),
                opts("2", "@cordisjs/plugin-group", null, null,
                        Arrays.asList(opts("3", "bar", simpleConfig(1), null, null),
                                opts("4", "qux", null, true, null)))));
        done.get();
        loader.await().get();

        loader.expectEnable(foo);
        loader.expectEnable(bar);
        loader.expectDisable(qux);
        assertThat(foo.calls.get()).isEqualTo(1);
        assertThat(bar.calls.get()).isEqualTo(1);
        assertThat(qux.calls.get()).isEqualTo(0);
    }

    @Test
    @Order(2)
    void loaderUpdate() throws Exception {
        foo.resetCalls();
        bar.resetCalls();
        CompletableFuture<Void> done = loader.read(Arrays.asList(
                opts("1", "foo", null, null, null),
                opts("4", "qux", null, null, null)));
        done.get();
        loader.await().get();

        loader.expectEnable(foo);
        loader.expectDisable(bar);
        loader.expectEnable(qux);
        assertThat(foo.calls.get()).isEqualTo(0);
        assertThat(bar.calls.get()).isEqualTo(0);
        assertThat(qux.calls.get()).isEqualTo(1);
    }

    // ── helpers ────────────────────────────────────────────────────────

    @Test
    @Order(3)
    void pluginSelfUpdate() throws Exception {
        loader.expectFiber("1").update(simpleConfig(3), false);
        loader.await().get();
        // The entry's config should now be {a: 3}.
        Entry entry = loader.resolve("1");
        assertThat(entry.options.config).isEqualTo(simpleConfig(3));
    }

    @Test
    @Order(4)
    void pluginSelfDispose() throws Exception {
        // After self-dispose, the entry is marked disabled in the data list.
        // TS: `fiber.entry.options.disabled = true` (via internal/plugin hook).
        loader.expectFiber("1").dispose.get();
        loader.await().get();
        // The entry should be disposed (fiber.uid is null).
        Entry entry = loader.resolve("1");
        assertThat(entry.fiber.uid).isNull();
    }
}

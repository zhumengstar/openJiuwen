package com.openjiuwen.swarm.plugin.cordis.plugin.loader;

import com.openjiuwen.swarm.plugin.cordis.core.Context;
import com.openjiuwen.swarm.plugin.cordis.core.Fiber;
import com.openjiuwen.swarm.plugin.cordis.core.Plugin;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Port of {@code packages/loader/tests/utils.ts} — {@code MockLoader}.
 *
 * <p>A test-only {@link Loader} that records the root group's
 * {@code data} list and resolves plugin names from an in-memory
 * {@code modules} map (instead of Node's {@code import()}).
 *
 * <p><b>Adaptations:</b>
 * <ul>
 *   <li>TS {@code mock.fn(plugin)} wraps the callback in a Node
 *       {@code Mock} with call tracking; Java uses a
 *       {@link CallTracker} that counts invocations and can be
 *       reset.</li>
 *   <li>TS {@code Object.defineProperty(plugin, 'name', {value: name})}
 *       → the {@link CallTracker} carries the name directly.</li>
 *   <li>TS {@code ctx.on('internal/get', ...)} intercepts
 *       {@code ctx.loader} before the fiber runtime is set; Java's
 *       {@code ctx.loader()} accessor already tolerates a missing
 *       loader, so the intercept is omitted.</li>
 * </ul>
 */
public class MockLoader extends Loader {

    /**
     * The root group's data list (mirrors {@code this.data = this.root.data}).
     */
    public List<EntryOptions> data;

    /**
     * Registered mock plugins keyed by name.
     */
    public Map<String, CallTracker> modules = new LinkedHashMap<>();

    public MockLoader(Context ctx) {
        super(ctx);
        this.data = this.root.data;
    }

    /**
     * TS {@code write()} — sync {@code this.data} with {@code this.root.data}.
     */
    @Override
    public void write() {
        this.data = this.root.data;
    }

    /**
     * TS {@code async read(data)} — set data, update root, await.
     */
    public CompletableFuture<Void> read(List<EntryOptions> data) {
        this.data = data;
        return root.update(data).thenCompose(v -> await());
    }

    /**
     * TS {@code async import(name)} — resolve {@code @cordisjs/plugin-group}
     * to the {@link Group} class, else from {@code modules}.
     */
    @Override
    protected Object doImport(String name) {
        if ("@cordisjs/plugin-group".equals(name)) {
            return Group.class;
        }
        CallTracker tracker = modules.get(name);
        return tracker;
    }

    /**
     * TS {@code mock(name, plugin)} — wrap {@code plugin} in a tracked
     * function, assign {@code name}, and register in {@code modules}.
     */
    public CallTracker mock(String name, Function<Context, Object> plugin) {
        CallTracker tracker = new CallTracker(name, plugin);
        modules.put(name, tracker);
        return tracker;
    }

    // ── expect helpers (from TS `declare module` augmentation) ─────────

    /**
     * TS {@code expectEnable(plugin)} — the plugin's runtime exists.
     */
    public void expectEnable(CallTracker plugin) {
        if (ctx.registry().get(plugin) == null) {
            throw new AssertionError("expected plugin " + plugin.name() + " to be enabled");
        }
    }

    /**
     * TS {@code expectDisable(plugin)} — the plugin's runtime does not exist.
     */
    public void expectDisable(CallTracker plugin) {
        if (ctx.registry().get(plugin) != null) {
            throw new AssertionError("expected plugin " + plugin.name() + " to be disabled");
        }
    }

    /**
     * TS {@code expectFiber(id)} — resolve an entry's fiber.
     */
    public Fiber expectFiber(String id) {
        Entry entry = store.get(id);
        if (entry == null || entry.fiber == null) {
            throw new AssertionError("expected fiber " + id + " to exist");
        }
        return entry.fiber;
    }

    /**
     * A tracked wrapper around a TS {@code Plugin.Function}. Counts
     * calls and can be reset. Implements {@link Plugin} so it can be
     * registered directly.
     */
    /**
     * A no-op plugin, loadable by name (used with Loader.builtins).
     */
    public static class NoopPlugin implements Plugin {
        @Override
        public void apply(Context ctx, Object config) {
        }

        @Override
        public String name() {
            return "noop";
        }
    }

    public static class CallTracker implements Plugin {
        public final AtomicInteger calls = new AtomicInteger(0);
        private final String pluginName;
        private final Function<Context, Object> fn;

        public CallTracker(String name, Function<Context, Object> fn) {
            this.pluginName = name;
            this.fn = fn;
        }

        @Override
        public String name() {
            return pluginName;
        }

        @Override
        public void apply(Context ctx, Object config) throws Throwable {
            calls.incrementAndGet();
            Object ret = fn.apply(ctx);
            if (ret instanceof com.openjiuwen.swarm.plugin.cordis.core.AsyncDisposable d) ctx.fiber().collect(d);
            else if (ret instanceof com.openjiuwen.swarm.plugin.cordis.core.Disposable<?> d) ctx.fiber().collect(d);
            else if (ret instanceof Runnable r) ctx.fiber().collect(r);
            else if (ret instanceof java.util.function.Consumer<?>) {
                @SuppressWarnings("unchecked")
                java.util.function.Consumer<Context> c = (java.util.function.Consumer<Context>) ret;
                ctx.fiber().collect(() -> c.accept(ctx));
            }
        }

        public void resetCalls() {
            calls.set(0);
        }
    }
}

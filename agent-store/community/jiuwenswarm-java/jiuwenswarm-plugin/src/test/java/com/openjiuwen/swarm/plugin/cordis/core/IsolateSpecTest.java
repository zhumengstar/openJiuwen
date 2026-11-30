package com.openjiuwen.swarm.plugin.cordis.core;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Port of {@code packages/core/tests/isolate.spec.ts}. The 3 it-blocks:
 * isolated context, shared label, isolated event.
 *
 * <p><b>Adaptations:</b>
 * <ul>
 *   <li>TS Proxy property access {@code root.foo} → Java {@code root.get("foo")}.</li>
 *   <li>TS {@code mock.fn()} → {@link AtomicInteger}.</li>
 *   <li>TS {@code await sleep()} for microtask flushing is not needed here
 *       because our Fiber lifecycle is synchronous.</li>
 *   <li>TS {@code root.provide('foo', { bar: 100 })} returns a disposer;
 *       Java {@code root.provide('foo', value)} returns an
 *       {@link AsyncDisposable}.</li>
 *   <li>The "isolated event" test uses a Service that emits a 'custom-event'
 *       from its constructor. Since our Service's constructor only calls
 *       {@code provide(name, this)}, the emit must happen in the constructor
 *       body after {@code super(ctx, name)} — which we do.</li>
 * </ul>
 */
class IsolateSpecTest {

    // ── isolated context ────────────────────────────────────────────────

    /**
     * TS: register the same plugin on root, ctx1 = root.isolate('foo'), and
     * ctx2 = root.isolate('foo'). The plugin injects 'foo' and runs apply.
     * Provide 'foo' on root → root sees it, ctx1/ctx2 don't (isolated). After
     * dispose0, root loses foo. Provide on ctx1 → ctx1 sees its own. Provide
     * on ctx2 → ctx2 sees its own. callback counts the number of (re)loads.
     */
    @Test
    void isolatedContext() throws Exception {
        AtomicInteger callback = new AtomicInteger(0);
        AtomicInteger disposeCount = new AtomicInteger(0);

        final class IsolatePlugin implements Plugin {
            @Override
            public void apply(Context ctx, Object config) {
                callback.incrementAndGet();
                ctx.effect(() -> (Disposable<java.util.concurrent.CompletableFuture<Void>>)
                        () -> {
                            disposeCount.incrementAndGet();
                            return null;
                        }, "isolate-plugin");
            }

            @Override
            public Map<String, Object> inject() {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("foo", null);
                return m;
            }

            @Override
            public String name() {
                return "IsolatePlugin";
            }
        }
        IsolatePlugin plugin = new IsolatePlugin();

        Context root = new Context();
        root.plugin(plugin, null);
        Context ctx1 = root.isolate("foo");
        ctx1.plugin(plugin, null);
        Context ctx2 = root.isolate("foo");
        ctx2.plugin(plugin, null);

        AsyncDisposable dispose0 = root.provide("foo", Map.of("bar", 100));
        assertThat(((Map<?, ?>) root.get("foo")).get("bar")).isEqualTo(100);
        assertThat(ctx1.get("foo", false)).isNull();
        assertThat(ctx2.get("foo", false)).isNull();
        // Only the root-registered plugin reloads when foo is provided on root.
        assertThat(callback.get()).isEqualTo(1);
        assertThat(disposeCount.get()).isEqualTo(0);

        AsyncDisposable dispose1 = ctx1.provide("foo", Map.of("bar", 200));
        assertThat(((Map<?, ?>) root.get("foo")).get("bar")).isEqualTo(100);
        assertThat(((Map<?, ?>) ctx1.get("foo")).get("bar")).isEqualTo(200);
        assertThat(ctx2.get("foo", false)).isNull();
        // ctx1's plugin now reloads (foo was provided to its isolate scope).
        assertThat(callback.get()).isEqualTo(2);
        assertThat(disposeCount.get()).isEqualTo(0);

        dispose0.get().join();
        // After root's foo is unprovided, root no longer sees it, but ctx1's
        // isolate-scoped provide persists.
        assertThat(root.get("foo", false)).isNull();
        assertThat(((Map<?, ?>) ctx1.get("foo")).get("bar")).isEqualTo(200);
        assertThat(ctx2.get("foo", false)).isNull();
        // The root-registered plugin unloads (foo lost on root) → dispose fires.
        assertThat(callback.get()).isEqualTo(2);
        assertThat(disposeCount.get()).isEqualTo(1);

        AsyncDisposable dispose2 = ctx2.provide("foo", Map.of("bar", 300));
        assertThat(root.get("foo", false)).isNull();
        assertThat(((Map<?, ?>) ctx1.get("foo")).get("bar")).isEqualTo(200);
        assertThat(((Map<?, ?>) ctx2.get("foo")).get("bar")).isEqualTo(300);
        // ctx2's plugin reloads.
        assertThat(callback.get()).isEqualTo(3);
        assertThat(disposeCount.get()).isEqualTo(1);
    }

    // ── shared label ───────────────────────────────────────────────────

    /**
     * TS: same plugin registered on root, ctx1 = root.isolate('foo', label),
     * and ctx2 = root.isolate('foo', label). Shared label means ctx1 and ctx2
     * share the same isolate scope. Provide on ctx1 → both ctx1 and ctx2 see
     * it. Disposing the ctx1 provide unloads both.
     */
    @Test
    void sharedLabel() throws Exception {
        AtomicInteger callback = new AtomicInteger(0);
        AtomicInteger disposeCount = new AtomicInteger(0);

        final class SharedPlugin implements Plugin {
            @Override
            public void apply(Context ctx, Object config) {
                callback.incrementAndGet();
                ctx.effect(() -> (Disposable<java.util.concurrent.CompletableFuture<Void>>)
                        () -> {
                            disposeCount.incrementAndGet();
                            return null;
                        }, "shared-plugin");
            }

            @Override
            public Map<String, Object> inject() {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("foo", null);
                return m;
            }

            @Override
            public String name() {
                return "SharedPlugin";
            }
        }
        SharedPlugin plugin = new SharedPlugin();
        Object label = "shared-label";

        Context root = new Context();
        root.plugin(plugin, null);
        Context ctx1 = root.isolate("foo", label);
        ctx1.plugin(plugin, null);
        Context ctx2 = root.isolate("foo", label);
        ctx2.plugin(plugin, null);
        // No reload yet (no provide).
        assertThat(callback.get()).isEqualTo(0);

        AsyncDisposable dispose0 = root.provide("foo", Map.of("bar", 100));
        assertThat(((Map<?, ?>) root.get("foo")).get("bar")).isEqualTo(100);
        assertThat(ctx1.get("foo", false)).isNull();
        assertThat(ctx2.get("foo", false)).isNull();
        assertThat(callback.get()).isEqualTo(1);
        assertThat(disposeCount.get()).isEqualTo(0);

        AsyncDisposable dispose12 = ctx1.provide("foo", Map.of("bar", 200));
        assertThat(((Map<?, ?>) root.get("foo")).get("bar")).isEqualTo(100);
        assertThat(((Map<?, ?>) ctx1.get("foo")).get("bar")).isEqualTo(200);
        // ctx2 shares the label with ctx1, so it also sees foo now.
        assertThat(((Map<?, ?>) ctx2.get("foo")).get("bar")).isEqualTo(200);
        // Both ctx1 and ctx2 plugins reload.
        assertThat(callback.get()).isEqualTo(3);
        assertThat(disposeCount.get()).isEqualTo(0);

        dispose12.get().join();
        assertThat(((Map<?, ?>) root.get("foo")).get("bar")).isEqualTo(100);
        assertThat(ctx1.get("foo", false)).isNull();
        assertThat(ctx2.get("foo", false)).isNull();
        assertThat(callback.get()).isEqualTo(3);
        // Both ctx1 and ctx2 unload.
        assertThat(disposeCount.get()).isEqualTo(2);
    }

    // ── isolated event ─────────────────────────────────────────────────

    /**
     * TS: a Service 'Foo' whose constructor emits 'custom-event' on its own
     * ctx with {@code this} (the Foo instance) as thisArg. Registering on
     * ctx = root.isolate('foo') means events emitted with thisArg=Foo (which
     * has Service's [filter] method) don't reach root's listeners (isolation).
     * So outer (root's listener) is not called, inner (ctx's listener) is.
     *
     * <p><b>Java adaptation:</b> Service in Java does not implement
     * {@link Context.Filterable}, so the filter isn't applied when Foo is
     * passed as thisArg. To preserve the TS behaviour, we attach the filter
     * explicitly by making FooService implement Filterable whose
     * {@code cordisFilter()} returns a predicate that calls Service's filter
     * method against the hook's ctx.
     */
    @Test
    void isolatedEvent() throws Exception {
        AtomicInteger outer = new AtomicInteger(0);
        AtomicInteger inner = new AtomicInteger(0);
        IsolateEventFoo.outer = outer;
        IsolateEventFoo.inner = inner;
        final String EVENT = "custom-event";
        IsolateEventFoo.EVENT = EVENT;

        Context root = new Context();
        Context ctx = root.isolate("foo");
        root.on(EVENT, args -> outer.incrementAndGet());
        ctx.on(EVENT, args -> inner.incrementAndGet());
        root.registry().plugin(IsolateEventFoo.class, null, ctx);

        assertThat(outer.get()).isEqualTo(0);
        assertThat(inner.get()).isEqualTo(1);
    }

    /**
     * Static Service for {@link #isolatedEvent()} so reflective instantiation works.
     */
    public static class IsolateEventFoo extends Service implements Context.Filterable {
        static AtomicInteger outer;
        static AtomicInteger inner;
        static String EVENT;

        public IsolateEventFoo(Context ctx, Object config) {
            super(ctx, "foo");
            // Emit with `this` as thisArg so Service's filter applies. Without
            // thisArg the dispatch has no filter and both listeners would fire.
            this.ctx.emit(this, EVENT);
        }

        @Override
        public java.util.function.Predicate<Context> cordisFilter() {
            // Service.filter checks ctx.isolate[name] === this.ctx.isolate[name].
            return hookCtx -> this.filter(hookCtx);
        }
    }
}

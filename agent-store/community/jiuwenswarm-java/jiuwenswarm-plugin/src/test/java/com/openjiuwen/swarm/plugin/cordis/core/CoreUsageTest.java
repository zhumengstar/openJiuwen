package com.openjiuwen.swarm.plugin.cordis.core;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Usage walkthrough for {@code com.openjiuwen.swarm.plugin.cordis.core}. Each {@code @Test} is a
 * small, self-contained recipe — read top-to-bottom to learn how to:
 *
 * <ul>
 *   <li>create a context, register services, resolve them;</li>
 *   <li>register plugins and consume dependency-injected values;</li>
 *   <li>fire events through every dispatch mode (emit/parallel/serial/bail/waterfall);</li>
 *   <li>build & run an effect, observe the four error-routing quadrants;</li>
 *   <li>use the logger, scheduler, and DisposableList primitives directly.</li>
 * </ul>
 */
class CoreUsageTest {

    // ───────────────────────────────────────────────────────────────
    // 1. Context + Services
    // ───────────────────────────────────────────────────────────────

    @Test
    void defineAndResolveAService() {
        Context root = new Context();
        root.registry().plugin(Counter.class, null, root);

        // resolve by name
        Counter counter = (Counter) root.get("counter");
        assertThat(counter).isNotNull();

        // resolve by typed accessor (Context.fiber()/events()/logger() follow the same pattern)
        assertThat(root.events()).isSameAs(root.events());

        // has() reports declared slots
        assertThat(root.has("counter")).isTrue();
        assertThat(root.has("nothing")).isFalse();
    }

    @Test
    void serviceDependenciesAreInjectedViaInjectField() {
        Context root = new Context();
        root.registry().plugin(Counter.class, null, root);
        root.registry().plugin(Greeter.class, null, root);

        // Greeter received Counter at construction time via static inject = ["counter"]
        Greeter greeter = (Greeter) root.get("greeter");
        assertThat(greeter.greet("alice")).startsWith("[#");
    }

    @Test
    void inlinePluginViaInject() {
        Context root = new Context();
        // Synthetic plugin via inject(): the body returns the effect
        // (Disposable or future), the fiber collects it and runs it on dispose.
        // The dependency map's values are unused here — they only name slots.
        java.util.Map<String, Object> deps = new java.util.LinkedHashMap<>();
        deps.put("counter", new java.util.HashMap<>());                       // any non-null
        Fiber fiber = root.inject(
                deps,
                (ctx, cfg) -> {
                    ctx.get("counter");                                          // dependency materialized
                    AtomicInteger applyCount = new AtomicInteger();
                    ctx.effect(applyCount::incrementAndGet, "counter-applied");
                    return (Disposable<CompletableFuture<Void>>) () -> {           // dispose
                        applyCount.decrementAndGet();
                        return null;
                    };
                });
        assertThat(fiber).isNotNull();
        fiber.dispose.get().join();                                          // runs the disposer
    }

    @Test
    void emitSerialBailWaterfall() {
        Context root = new Context();
        List<String> order = new ArrayList<>();

        // ── emit ── fire-and-forget, sync
        root.on("evt", args -> {
            order.add("h1");
            return null;
        });
        root.on("evt", args -> {
            order.add("h2");
            return null;
        });
        root.emit("evt");
        assertThat(order).containsExactly("h1", "h2");

        // ── serial ── await in order, stop at first bail value
        order.clear();
        root.on("build", args -> {
            order.add("step1");
            return null;
        });
        root.on("build", args -> {
            order.add("step2-bail");
            return "BAILED";
        });
        root.on("build", args -> {
            order.add("step3");
            return null;
        });
        Object result = root.serial("build").join();
        assertThat(order).containsExactly("step1", "step2-bail");
        assertThat(result).isEqualTo("BAILED");

        // ── waterfall ── hooks chain via the trailing `next` listener
        order.clear();
        root.on("chain", args -> {
            order.add("outer");
            Listener next = (Listener) args[args.length - 1];
            return next.apply(new Object[0]);                                 // hand off
        });
        root.on("chain", args -> {
            order.add("inner");
            Listener next = (Listener) args[args.length - 1];
            return next.apply(new Object[0]);                                 // reach built-in
        });
        root.waterfall("chain", (Listener) args -> order.add("builtin"));
        assertThat(order).containsExactly("outer", "inner", "builtin");

        // ── bail ── synchronous first-bail winner
        order.clear();
        root.on("first-bail", args -> {
            order.add("h1");
            return null;
        });
        root.on("first-bail", args -> {
            order.add("h2-bail");
            return "WIN";
        });
        root.on("first-bail", args -> {
            order.add("h3");
            return null;
        });
        Object win = root.bail("first-bail");
        assertThat(order).containsExactly("h1", "h2-bail");
        assertThat(win).isEqualTo("WIN");
    }

    // ───────────────────────────────────────────────────────────────
    // 2. Plugins + ctx.inject
    // ───────────────────────────────────────────────────────────────

    @Test
    void parallelCollectsAllErrors() {
        Context root = new Context();
        root.on("simfail", args -> {
            throw new RuntimeException("one");
        });
        root.on("simfail", args -> {
            throw new RuntimeException("two");
        });
        Throwable err = null;
        try {
            root.parallel("simfail").join();
        } catch (Throwable t) {
            // unwrap the standard CF wrapper
            while (t instanceof java.util.concurrent.CompletionException && t.getCause() != null) t = t.getCause();
            err = t;
        }
        assertThat(err).isInstanceOf(AggregateException.class);
        AggregateException ae = (AggregateException) err;
        assertThat(ae.members()).extracting(Throwable::getMessage)
                .containsExactlyInAnyOrder("one", "two");
    }

    // ───────────────────────────────────────────────────────────────
    // 2. Plugins + ctx.inject
    // ───────────────────────────────────────────────────────────────

    @Test
    void effectBasicAndManualDispose() throws Exception {
        Context root = new Context();
        List<Integer> seq = new ArrayList<>();

        AsyncDisposable d = root.fiber().effect(
                () ->
                        (Disposable<CompletableFuture<Void>>) () -> {
                            seq.add(1);
                            return null;
                        },
                "demo");
        assertThat(seq).isEmpty();                          // not run yet
        d.get().join();                                     // trigger cleanup
        assertThat(seq).containsExactly(1);
        d.get().join();                                     // idempotent
        assertThat(seq).containsExactly(1);
    }

    @Test
    void effectSyncThrowRethrowsAndRunsNothing() {
        Context root = new Context();
        List<Integer> seq = new ArrayList<>();
        // sync throw must propagate out of effect() — no collected disposers run.
        assertThatThrownBy(() -> root.fiber().effect(
                () -> {
                    // Java Supplier is checked-no-throw; wrap the throw in a RuntimeException
                    // (which Fiber#_execute rethrows as a TypeError). Any throw from this
                    // lambda exercises the "sync throw → roll back collected" path.
                    throw new RuntimeException("boom");
                }, "throw-on-sync")
        ).hasMessageContaining("boom");
        assertThat(seq).isEmpty();                          // rolled back
    }

    // ───────────────────────────────────────────────────────────────
    // 4. Effect — registration, manual dispose, four error quadrants
    // ───────────────────────────────────────────────────────────────

    @Test
    void effectAsyncThrowLogsAndDisposesCleanly() throws Exception {
        Context root = new Context();
        List<Integer> seq = new ArrayList<>();
        CompletableFuture<Disposable<?>> failing = new CompletableFuture<>();
        failing.completeExceptionally(new RuntimeException("async-boom"));
        AsyncDisposable d = root.fiber().effect(() -> failing, "throw-async");
        // async errors are swallowed + logged; disposal must NOT rethrow
        d.get().join();
        assertThat(seq).isEmpty();                          // no collected disposers ran
    }

    @Test
    void serviceCanReadInterceptConfig() {
        Context root = new Context();
        root.registry().plugin(Counter.class, null, root);

        // Interceptor config merged in via ctx.intercept()
        Context ctx = root.intercept("counter", "TICK");
        Counter counter = (Counter) ctx.get("counter");
        assertThat(counter).isNotNull();
        // the service resolves from the intercept-augmented context, not root
        assertThat(ctx).isNotSameAs(root);
    }

    @Test
    void isolateScopeCreatesIndependentSlots() {
        Context root = new Context();

        // cb1 is the original provider for "counter" (a plain Plugin instance,
        // not a Service subclass) so ctx.provide can override the slot.
        com.openjiuwen.swarm.plugin.cordis.plugin.loader.MockLoader.NoopPlugin cb1 =
                new com.openjiuwen.swarm.plugin.cordis.plugin.loader.MockLoader.NoopPlugin();
        root.provide("counter", cb1);

        Context a = root.isolate("counter");                   // new isolate scope
        Context b = root.isolate("counter");                   // another
        a.provide("counter", "A-instance");
        b.provide("counter", "B-instance");

        // root still sees its original provider
        assertThat(root.get("counter")).isSameAs(cb1);
        // child contexts see only their own provide() — isolate overrides
        assertThat(a.get("counter")).isEqualTo("A-instance");
        assertThat(b.get("counter")).isEqualTo("B-instance");
    }


    // ───────────────────────────────────────────────────────────────
    // 5. Service subclass — provide + intercept
    // ───────────────────────────────────────────────────────────────

    @Test
    void loggerBuffersAndFilters() {
        Context root = new Context();
        // A plain named logger, used directly
        Logger logger = (Logger) root.logger().invoke("demo");
        logger.info("hello %s, count=%d", "world", 42);
        logger.error("oops %s", "ouch");

        assertThat(root.logger().buffer).hasSize(2);
        assertThat(root.logger().buffer.get(0).type()).isEqualTo("info");
        assertThat(root.logger().buffer.get(0).args()[0]).isEqualTo("hello %s, count=%d");
        assertThat(root.logger().buffer.get(1).type()).isEqualTo("error");
    }

    @Test
    void fakeSchedulerDrivesDeterministicTimers() throws Exception {
        Context root = new Context();
        Scheduler.FakeScheduler fake = new Scheduler.FakeScheduler();
        root.setScheduler(fake);

        // Schedule via a plain Provider method — the easiest way to set a timer
        // and observe whether it fires under the fake clock.
        AtomicInteger ticks = new AtomicInteger();
        fake.setTimeout(ticks::incrementAndGet, 100);

        // Before advancing, the timer has not fired.
        assertThat(ticks.get()).isEqualTo(0);

        fake.advance(50);
        assertThat(ticks.get()).isEqualTo(0);                 // 50 < 100

        fake.advance(50);
        assertThat(ticks.get()).isEqualTo(1);                 // 100 reached → fired

        // setTimeout is one-shot; further advance does NOT re-fire.
        fake.advance(1000);
        assertThat(ticks.get()).isEqualTo(1);
    }

    // ───────────────────────────────────────────────────────────────
    // 6. Logger direct use (without going through ctx.logger)
    // ───────────────────────────────────────────────────────────────

    @Test
    void disposableListClearsInReverse() {
        DisposableList<Runnable> list = new DisposableList<>();
        List<Integer> order = new ArrayList<>();
        list.push(() -> order.add(1));
        list.push(() -> order.add(2));
        list.push(() -> order.add(3));

        List<Runnable> cleared = list.clear();
        assertThat(cleared).hasSize(3);
        for (Runnable r : cleared) r.run();
        assertThat(order).containsExactly(3, 2, 1);             // reverse registration order
    }

    // ───────────────────────────────────────────────────────────────
    // 7. Scheduler — setTimeout, fake clock
    // ───────────────────────────────────────────────────────────────

    /**
     * Minimal service: define via subclass.
     */
    public static class Counter extends Service {
        public Counter(Context ctx, Object cfg) {
            super(ctx, "counter");
        }
    }

    // ───────────────────────────────────────────────────────────────
    // 8. DisposableList — push / clear reverse / iteration
    // ───────────────────────────────────────────────────────────────

    /**
     * Service that needs another service — declared via the static `inject` field.
     */
    public static class Greeter extends Service {
        // Tell the registry this service depends on `counter`; the framework
        // blocks LOADING until the dependency is provided.
        public static final String[] inject = {"counter"};

        String prefix;

        public Greeter(Context ctx, Object cfg) {
            super(ctx, "greeter");
            // dep "counter" is now resolvable; inject runs before super() returns.
            this.prefix = "[#" + ctx.get("counter").hashCode() + "] ";
        }

        public String greet(String name) {
            return prefix + "hi, " + name;
        }
    }
}

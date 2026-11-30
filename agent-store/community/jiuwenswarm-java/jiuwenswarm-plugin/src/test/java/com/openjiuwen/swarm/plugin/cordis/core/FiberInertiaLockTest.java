package com.openjiuwen.swarm.plugin.cordis.core;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Port of the three {@code withTimers} inertia-lock cases from
 * {@code packages/core/tests/fiber.spec.ts}. The fake scheduler replaces
 * vitest's fake timers; {@code advance(ms)} runs due tasks inline like
 * {@code vi.advanceTimersByTimeAsync}.
 *
 * <p>The injected plugin body sleeps 1000ms (via the scheduler) then returns
 * a disposer that sleeps 1000ms — matching the TS {@code async () => {
 * await sleep(1000); return () => sleep(1000) }} shape.
 */
class FiberInertiaLockTest {

    /**
     * TS plugin body: {@code async () => { await sleep(1000); return () => sleep(1000) }}
     * — the async body IS the effect: the fiber awaits the returned promise
     * before going ACTIVE, and the disposer it returns runs (and is awaited)
     * on unload. Java rendering: the inject callback returns the delay future
     * that completes with the disposer; the fiber's _execute collects the
     * disposer when the future resolves.
     */
    private static java.util.function.BiFunction<Context, Object, Object> slowBody() {
        return (ctx, cfg) -> ctx.scheduler().delay(1000).thenApply(v ->
                (Disposable<CompletableFuture<Void>>) () -> ctx.scheduler().delay(1000));
    }

    @Test
    void inertiaLock1() {
        Context root = new Context();
        Scheduler.FakeScheduler fake = new Scheduler.FakeScheduler();
        root.setScheduler(fake);

        AsyncDisposable dispose = root.provide("foo", 1);
        Fiber fiber = root.inject(new java.util.LinkedHashMap<>(java.util.Collections.singletonMap("foo", null)),
                slowBody());

        fake.advance(400);
        assertThat(fiber.state).isEqualTo(FiberState.LOADING);
        dispose.get().join();
        fake.advance(400);
        assertThat(fiber.state).isEqualTo(FiberState.LOADING);
        fake.advance(400);
        assertThat(fiber.state).isEqualTo(FiberState.UNLOADING);
        root.provide("foo", 1);
        fake.advance(1000);
        assertThat(fiber.state).isEqualTo(FiberState.LOADING);
        fake.advance(1000);
        assertThat(fiber.state).isEqualTo(FiberState.ACTIVE);
    }

    @Test
    void inertiaLock2() {
        Context root = new Context();
        Scheduler.FakeScheduler fake = new Scheduler.FakeScheduler();
        root.setScheduler(fake);

        AsyncDisposable dispose = root.provide("foo", 1);
        Fiber fiber = root.inject(new java.util.LinkedHashMap<>(java.util.Collections.singletonMap("foo", null)),
                slowBody());

        fake.advance(400);
        assertThat(fiber.state).isEqualTo(FiberState.LOADING);
        dispose.get().join();
        fake.advance(400);
        assertThat(fiber.state).isEqualTo(FiberState.LOADING);
        root.provide("foo", 2);
        fake.advance(400);
        assertThat(fiber.state).isEqualTo(FiberState.ACTIVE);
    }

    @Test
    void inertiaLock3() {
        Context root = new Context();
        Scheduler.FakeScheduler fake = new Scheduler.FakeScheduler();
        root.setScheduler(fake);

        Fiber provider = root.registry().plugin(FooProvider.class, null, root);
        provider.await().join();
        Fiber fiber = root.inject(new java.util.LinkedHashMap<>(java.util.Collections.singletonMap("foo", null)),
                slowBody());

        fake.advance(400);
        assertThat(fiber.state).isEqualTo(FiberState.LOADING);
        fake.runAllTimers();
        assertThat(fiber.state).isEqualTo(FiberState.ACTIVE);
        provider.dispose.get().join();
        fake.runAllTimers();
        assertThat(fiber.state).isEqualTo(FiberState.PENDING);
    }

    /**
     * TS: class Foo extends Service { constructor(ctx) { super(ctx, 'foo') } }
     */
    public static class FooProvider extends Service {
        public FooProvider(Context ctx, Object config) {
            super(ctx, "foo");
        }
    }
}

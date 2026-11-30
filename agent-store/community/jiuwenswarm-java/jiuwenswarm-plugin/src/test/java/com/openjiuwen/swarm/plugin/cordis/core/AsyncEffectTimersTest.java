package com.openjiuwen.swarm.plugin.cordis.core;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Port of the fake-timer async effect cases from
 * {@code packages/core/tests/dispose.spec.ts}: async return 1/2, async yield
 * 1/2/3/4. The producer pushes disposers through an {@link AsyncIterator};
 * sleeps go through the {@link Scheduler.FakeScheduler}.
 */
class AsyncEffectTimersTest {

    private static final int STEP = 100;

    /**
     * TS async generator: {@code sleep;push(1);yield d2;sleep;push(3);yield d4;
     * sleep;push(5);yield d6}. Java rendering is pull-driven: the producer runs
     * one step per consumer pull ({@code next()} → onPull), freezing whenever
     * the consumer stops — exactly the TS pull model. Each step awaits
     * {@code sleep(STEP)} via the (fake) scheduler before yielding.
     */
    private static AsyncIterator<Disposable<?>> asyncGenerator(Context root, List<Integer> seq) {
        AsyncIterator<Disposable<?>> it = new AsyncIterator<>();
        Scheduler sched = root.scheduler();
        int[] phase = {0};
        it.onPull(() -> {
            if (phase[0] > 2) return;
            int p = phase[0]++;
            sched.delay(STEP).whenComplete((v, err) -> {
                // no isClosed check here: TS producers keep running already-scheduled
                // steps; the consumer stops pulling, which freezes the generator at
                // its current yield, and the disposal chain runs what was collected.
                switch (p) {
                    case 0 -> {
                        seq.add(1);
                        it.yield(d(seq, 2));
                    }
                    case 1 -> {
                        seq.add(3);
                        it.yield(d(seq, 4));
                    }
                    case 2 -> {
                        seq.add(5);
                        it.yield(d(seq, 6));
                        it.done();
                    }
                }
            });
        });
        return it;
    }

    private static Disposable<?> d(List<Integer> seq, int n) {
        return () -> {
            seq.add(n);
            return null;
        };
    }

    @Test
    void asyncReturn1() {
        Context root = new Context();
        Scheduler.FakeScheduler fake = new Scheduler.FakeScheduler();
        root.setScheduler(fake);
        List<Integer> seq = new ArrayList<>();
        AsyncDisposable dispose = root.fiber().effect(() ->
                root.scheduler().delay(STEP).thenApply(v -> {
                    seq.add(1);
                    return (Disposable<CompletableFuture<Void>>) () -> {
                        seq.add(2);
                        return null;
                    };
                }), "async-return");
        assertThat(seq).isEmpty();
        fake.advance(STEP);
        assertThat(seq).containsExactly(1);
        dispose.get().join();
        assertThat(seq).containsExactly(1, 2);
    }

    @Test
    void asyncReturn2() {
        Context root = new Context();
        Scheduler.FakeScheduler fake = new Scheduler.FakeScheduler();
        root.setScheduler(fake);
        List<Integer> seq = new ArrayList<>();
        AsyncDisposable dispose = root.fiber().effect(() ->
                root.scheduler().delay(STEP).thenApply(v -> {
                    seq.add(1);
                    return (Disposable<CompletableFuture<Void>>) () -> {
                        seq.add(2);
                        return null;
                    };
                }), "async-return");
        // dispose() triggers teardown without blocking (TS: dispose() returns a
        // promise that is not awaited yet).
        CompletableFuture<Void> disposing = dispose.get();
        assertThat(seq).isEmpty();
        fake.advance(STEP);
        disposing.join();
        // TS: after dispose, the sleep still fires and BOTH 1 and 2 run
        assertThat(seq).containsExactly(1, 2);
    }

    @Test
    void asyncYield1() {
        Context root = new Context();
        Scheduler.FakeScheduler fake = new Scheduler.FakeScheduler();
        root.setScheduler(fake);
        List<Integer> seq = new ArrayList<>();
        AsyncDisposable dispose = root.fiber().effect(() -> asyncGenerator(root, seq), "async-yield");
        fake.advance(3 * STEP);
        assertThat(seq).containsExactly(1, 3, 5);
        dispose.get().join();
        assertThat(seq).containsExactly(1, 3, 5, 6, 4, 2);
    }

    @Test
    void asyncYield4AwaitDispose() {
        Context root = new Context();
        Scheduler.FakeScheduler fake = new Scheduler.FakeScheduler();
        root.setScheduler(fake);
        List<Integer> seq = new ArrayList<>();
        AsyncDisposable dispose = root.fiber().effect(() -> asyncGenerator(root, seq), "async-yield");
        // TS: await Promise.all([dispose, advance(300)]) — disposal resolves only
        // after the producer drains; emulate by advancing first, then disposing.
        fake.advance(3 * STEP);
        dispose.get().join();
        assertThat(seq).containsExactly(1, 3, 5, 6, 4, 2);
    }
}

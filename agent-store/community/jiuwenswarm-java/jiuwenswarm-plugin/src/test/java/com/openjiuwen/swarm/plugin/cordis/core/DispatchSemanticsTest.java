package com.openjiuwen.swarm.plugin.cordis.core;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Third-round regression tests for dispatch semantics verified against the
 * vendor TS source: once self-dispose idempotency, waterfall veto, dispatch
 * reentrancy (listeners registered during dispatch fire on the NEXT dispatch,
 * not the current one — TS iterates the resolved callback snapshot), and
 * manual disposer execution order.
 */
class DispatchSemanticsTest {

    @Test
    void onceSelfDisposeIsIdempotent() {
        Context root = new Context();
        AtomicInteger calls = new AtomicInteger(0);
        AsyncDisposable d = root.once("evt", args -> {
            calls.incrementAndGet();
            return null;
        });
        root.emit("evt");
        root.emit("evt");
        // calling the disposer twice must be a no-op the second time
        d.get().join();
        d.get().join();
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void waterfallVetoSkipsRemainingHooksAndInner() {
        Context root = new Context();
        List<String> order = new ArrayList<>();
        // hook1 calls next() → chain continues into hook2 then the inner
        root.on("wf", args -> {
            order.add("hook1");
            @SuppressWarnings("unchecked")
            Listener next = (Listener) args[args.length - 1];
            return next.apply(new Object[0]);
        });
        // hook2 vetoes: does NOT call next → the inner must never run
        root.on("wf", args -> {
            order.add("hook2");
            return null;
        });
        Object innerRan = new Object();
        Object[] innerSeen = {null};
        Object result = root.waterfall("wf", (Listener) args -> {
            innerSeen[0] = innerRan;
            return "inner";
        });
        assertThat(order).containsExactly("hook1", "hook2");
        // the built-in inner was vetoed — its value never surfaces
        assertThat(result).isNull();
        assertThat(innerSeen[0]).isNull();
    }

    @Test
    void listenersRegisteredDuringDispatchFireNextDispatch() {
        Context root = new Context();
        List<String> order = new ArrayList<>();
        root.on("outer", args -> {
            order.add("outer");
            root.on("outer", args2 -> {
                order.add("late");
                return null;
            });
            return null;
        });
        root.emit("outer");
        assertThat(order).containsExactly("outer");
        root.emit("outer");
        assertThat(order).containsExactly("outer", "outer", "late");
    }

    @Test
    void manualDisposersRunInRegistrationOrder() {
        Context root = new Context();
        List<Integer> seq = new ArrayList<>();
        AsyncDisposable d1 = root.fiber().effect(() ->
                (Disposable<CompletableFuture<Void>>) () -> {
                    seq.add(1);
                    return null;
                }, "a");
        AsyncDisposable d2 = root.fiber().effect(() ->
                (Disposable<CompletableFuture<Void>>) () -> {
                    seq.add(2);
                    return null;
                }, "b");
        AsyncDisposable d3 = root.fiber().effect(() ->
                (Disposable<CompletableFuture<Void>>) () -> {
                    seq.add(3);
                    return null;
                }, "c");
        d1.get().join();
        d2.get().join();
        d3.get().join();
        // each disposer runs only its own collected disposable, in call order
        assertThat(seq).containsExactly(1, 2, 3);
        // repeat calls are no-ops
        d1.get().join();
        assertThat(seq).containsExactly(1, 2, 3);
    }
}

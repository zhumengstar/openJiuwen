package com.openjiuwen.swarm.plugin.cordis.core;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fifth-round: fiber unload must run disposables in REVERSE registration order (TS dispose.spec "yield dispose" → [3,2,1]).
 */
class FiberUnloadOrderTest {
    @Test
    void fiberUnloadRunsDisposablesInReverse() {
        Context root = new Context();
        List<Integer> seq = new ArrayList<>();
        root.fiber().effect(() -> (Disposable<Void>) () -> {
            seq.add(1);
            return null;
        }, "a");
        root.fiber().effect(() -> (Disposable<Void>) () -> {
            seq.add(2);
            return null;
        }, "b");
        root.fiber().effect(() -> (Disposable<Void>) () -> {
            seq.add(3);
            return null;
        }, "c");
        // unload the root fiber's effects via dispose()
        root.fiber().dispose.get().join();
        assertThat(seq).containsExactly(3, 2, 1);
    }
}

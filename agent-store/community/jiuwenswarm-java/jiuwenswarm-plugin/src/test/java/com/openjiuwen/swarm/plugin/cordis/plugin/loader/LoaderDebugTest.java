package com.openjiuwen.swarm.plugin.cordis.plugin.loader;

import com.openjiuwen.swarm.plugin.cordis.core.Context;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

/**
 * Minimal debug test to trace where the loader hangs.
 */
class LoaderDebugTest {

    private static java.util.Map<String, Object> simpleConfig(int a) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("a", a);
        return m;
    }

    @Test
    void debugLoaderInit() {
        System.out.println("[debug] creating context");
        Context root = new Context();
        MockLoader ml = new MockLoader(root);
        root.plugin(ml, null).await();

        MockLoader.CallTracker foo = ml.mock("foo",
                ctx -> ctx.on("internal/update", args -> null));
        MockLoader.CallTracker bar = ml.mock("bar",
                ctx -> ctx.on("internal/update", args -> null));
        MockLoader.CallTracker qux = ml.mock("qux",
                ctx -> ctx.on("internal/update", args -> null));

        EntryOptions e1 = new EntryOptions("1", "foo");
        EntryOptions e2 = new EntryOptions("2", "@cordisjs/plugin-group");
        e2.group = true;
        EntryOptions e3 = new EntryOptions("3", "bar");
        e3.config = simpleConfig(1);
        EntryOptions e4 = new EntryOptions("4", "qux");
        e4.disabled = true;
        e2.config = Arrays.asList(e3, e4);

        System.out.println("[debug] calling read([foo, group(bar, qux-disabled)])");
        try {
            ml.read(Arrays.asList(e1, e2)).get(10, java.util.concurrent.TimeUnit.SECONDS);
            System.out.println("[debug] read completed");
        } catch (Throwable t) {
            System.out.println("[debug] read threw: " + t);
        }

        System.out.println("[debug] store keys: " + ml.store.keySet());
        for (String id : ml.store.keySet()) {
            Entry e = ml.store.get(id);
            System.out.println("[debug] entry " + id + ": name=" + e.options.name
                    + " group=" + e.options.group + " disabled=" + e.options.disabled
                    + " fiber=" + (e.fiber != null ? e.fiber.uid : "null")
                    + " subgroup=" + (e.subgroup != null ? "yes" : "no"));
        }
        System.out.println("[debug] foo.calls=" + foo.calls.get());
        System.out.println("[debug] bar.calls=" + bar.calls.get());
        System.out.println("[debug] qux.calls=" + qux.calls.get());
        System.out.println("[debug] registry has foo: " + (root.registry().get(foo) != null));
        System.out.println("[debug] registry has bar: " + (root.registry().get(bar) != null));
        System.out.println("[debug] registry has qux: " + (root.registry().get(qux) != null));
        System.out.println("[debug] registry keys: " + root.registry().keys());
        System.out.println("[debug] bar identity: " + System.identityHashCode(bar) + " bar.class=" + bar.getClass());
        for (Object k : root.registry().keys()) {
            System.out.println("[debug] key " + k + " (" + k.getClass().getName() + "@" + System.identityHashCode(k) + ")");
        }

        System.out.println("[debug] DONE");
    }
}

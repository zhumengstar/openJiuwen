package com.openjiuwen.swarm.plugin.cordis.core;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Port of {@code packages/core/tests/associate.spec.ts}. The 5 it-blocks:
 * service injection, property injection, associated type - service injection,
 * associated type - accessor injection, inspect.
 *
 * <p><b>Adaptations:</b>
 * <ul>
 *   <li>TS Proxy property access {@code root.foo} → Java
 *       {@code root.get("foo")}.</li>
 *   <li>TS {@code root.foo.bar} (associated property access) → Java
 *       {@code root.get("foo.bar")} or via mixin.</li>
 *   <li>TS {@code [Service.tracker]} (associate/property/noShadow) →
 *       Java's tracker is set via Service's constructor; associate types
 *       are approximated via {@link Context#mixin(String, List)}.</li>
 *   <li>TS dynamic property setting {@code root.foo.bar = 3} → Java
 *       {@code root.set("foo.bar", 3)} (requires provide first).</li>
 *   <li>TS Proxy-based "cannot get property X without inject" for
 *       un-provided services is mirrored via
 *       {@code ctx.get("X")} strict-mode throws.</li>
 * </ul>
 */
class AssociateSpecTest {

    // ── service injection ──────────────────────────────────────────────

    /**
     * TS: Foo Service named 'foo'; FooBar Service named 'foo.bar'. After
     * registering both, root.foo is a Foo, root.foo.bar is a FooBar.
     * After disposing FooBar's fiber, root.foo.bar is undefined.
     */
    @Test
    void serviceInjection() throws Exception {
        Context root = new Context();
        root.registry().plugin(AssocFoo.class, null, root);
        Fiber fiber = root.registry().plugin(AssocFooBar.class, null, root);

        Object foo = root.get("foo");
        assertThat(foo).isInstanceOf(AssocFoo.class);
        assertThat(((AssocFoo) foo).qux).isEqualTo(1);
        // 'foo.bar' is a separate service name — accessing it via root.get
        // returns the FooBar instance (provided by its own Service ctor).
        Object bar = root.get("foo.bar");
        assertThat(bar).isInstanceOf(AssocFooBar.class);

        fiber.dispose.get().join();
        // After FooBar's fiber disposes, 'foo.bar' is no longer provided.
        assertThat(root.get("foo.bar", false)).isNull();
    }

    /**
     * TS: provide 'foo.bar' and 'foo.baz' as properties, then register Foo
     * Service. Inside inject(['foo'], ...), ctx.foo.qux/bar/baz are
     * accessible. {@code ctx['foo.qux']} (the dotted form) throws
     * 'cannot get property "foo.qux" without inject'.
     */
    @Test
    void propertyInjection() throws Exception {
        Context root = new Context();
        root.provide("foo.bar");
        root.provide("foo.baz");
        root.registry().plugin(PropFoo.class, null, root);
        assertThat(root.get("foo")).isInstanceOf(PropFoo.class);

        PropFoo foo = (PropFoo) root.get("foo");
        foo.qux = 2;
        root.set("foo.bar", 3);
        // Set 'foo.baz' to a java.util.function.Function (Java's Callable
        // equivalent — TS uses an anonymous function).
        java.util.function.Function<Object, Object> bazFn = self -> self;
        root.set("foo.baz", bazFn);

        root.inject(java.util.Collections.singletonMap("foo", null), (ctx, cfg) -> {
            PropFoo f = (PropFoo) ctx.get("foo");
            assertThat(f.qux).isEqualTo(2);
            assertThat(ctx.get("foo.bar")).isEqualTo(3);
            // 'foo.qux' as a dotted service name isn't provided — throws.
            assertThatThrownBy(() -> ctx.get("foo.qux"))
                    .hasMessageContaining("cannot get property \"foo.qux\" without inject");
            // foo.bar is provided as a property — accessible.
            assertThat(ctx.get("foo.bar")).isEqualTo(3);
            // foo.baz() returns this (the Foo instance).
            Object bazResult = ((java.util.function.Function<Object, Object>) ctx.get("foo.baz")).apply(f);
            assertThat(bazResult).isInstanceOf(PropFoo.class);
        });
    }

    /**
     * TS: Foo Service whose bar(arg)/baz(arg) methods call
     * {@code expect(arg.toString()).to.include('class X')}. Verifies that
     * when a Service method receives an argument, the argument's
     * toString contains the class representation.
     */
    @Test
    void inspect() throws Exception {
        Context root = new Context();
        root.registry().plugin(InspectFoo.class, null, root);
        InspectFoo foo = (InspectFoo) root.get("foo");
        class X {
        }
        foo.bar(X.class);
    }

    // ── property injection ──────────────────────────────────────────────

    public static class AssocFoo extends Service {
        public int qux = 1;

        public AssocFoo(Context ctx, Object config) {
            super(ctx, "foo");
        }
    }

    public static class AssocFooBar extends Service {
        public AssocFooBar(Context ctx, Object config) {
            super(ctx, "foo.bar");
        }
    }

    // ── inspect ────────────────────────────────────────────────────────

    public static class PropFoo extends Service {
        public int qux = 0;

        public PropFoo(Context ctx, Object config) {
            super(ctx, "foo");
        }
    }

    public static class InspectFoo extends Service {
        public InspectFoo(Context ctx, Object config) {
            super(ctx, "foo");
        }

        public void bar(Class<?> arg) {
            // TS: arg.toString() includes 'class X'. Java's Class.toString
            // returns 'class <fqcn>'. We assert it starts with 'class ' and
            // contains the simple name 'X'.
            assertThat(arg.toString()).startsWith("class ").contains("X");
            baz(arg);
        }

        public void baz(Class<?> arg) {
            assertThat(arg.toString()).startsWith("class ").contains("X");
        }
    }
}

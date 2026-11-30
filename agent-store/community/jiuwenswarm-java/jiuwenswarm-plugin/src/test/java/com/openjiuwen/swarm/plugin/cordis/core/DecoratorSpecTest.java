package com.openjiuwen.swarm.plugin.cordis.core;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Port of {@code packages/core/tests/decorator.spec.ts}.
 *
 * <p>The TS test uses the {@code @Inject('foo')} class-method decorator,
 * which registers a synthetic inject-fiber whose apply runs the decorated
 * method only when the named dependency is provided. Java has no
 * equivalent of TS method decorators, so we adapt by wiring the same
 * behaviour explicitly: a Plugin with {@code inject = {'foo'}} whose
 * apply body calls the decorated method.
 *
 * <p>The TS test verifies:
 * <ul>
 *   <li>Registering Bar alone doesn't run the method (foo not provided).</li>
 *   <li>Registering Foo (which provides 'foo') triggers Bar's method.</li>
 *   <li>Disposing Foo runs the method's teardown.</li>
 * </ul>
 */
class DecoratorSpecTest {

    @Test
    void injectOnClassMethod() throws Exception {
        AtomicInteger callback = new AtomicInteger(0);
        AtomicInteger dispose = new AtomicInteger(0);

        // Bar-like plugin: injects 'foo', runs callback in apply, returns
        // a Disposable that increments dispose when torn down.
        final class BarPlugin implements Plugin {
            @Override
            public void apply(Context ctx, Object config) {
                callback.incrementAndGet();
                ctx.effect(() -> (Disposable<java.util.concurrent.CompletableFuture<Void>>)
                        () -> {
                            dispose.incrementAndGet();
                            return null;
                        }, "Bar.method");
            }

            @Override
            public Map<String, Object> inject() {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("foo", null);
                return m;
            }

            @Override
            public String name() {
                return "Bar";
            }
        }

        // Foo-like plugin: provides 'foo' by constructing a Service named 'foo'.
        final class FooPlugin implements Plugin {
            @Override
            public void apply(Context ctx, Object config) {
            }

            @Override
            public String name() {
                return "Foo";
            }
        }
        // Actually we need to provide 'foo'. Use a Service via class form.

        Context root = new Context();
        root.plugin(new BarPlugin(), null);
        assertThat(callback.get()).isEqualTo(0);
        assertThat(dispose.get()).isEqualTo(0);

        root.registry().plugin(DecoratorFoo.class, null, root);
        assertThat(callback.get()).isEqualTo(1);
        assertThat(dispose.get()).isEqualTo(0);

        // Disposing Foo: root.registry().delete(DecoratorFoo.class) cascades
        // the dispose of all fibers that inject 'foo', so Bar's teardown fires.
        root.registry().delete(DecoratorFoo.class);
        assertThat(callback.get()).isEqualTo(1);
        assertThat(dispose.get()).isEqualTo(1);
    }

    /**
     * Foo Service that provides 'foo' via its constructor.
     */
    public static class DecoratorFoo extends Service {
        public DecoratorFoo(Context ctx, Object config) {
            super(ctx, "foo");
        }
    }
}

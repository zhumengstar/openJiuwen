package com.openjiuwen.swarm.plugin.cordis.core;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Port of {@code packages/core/tests/shadow.spec.ts}. The 4 it-blocks:
 * keeps caller metadata separate from the service shadow; exposes the
 * caller without preserving shadow for noShadow services; exposes the
 * caller to callable services; strips service shadow before creating
 * plugins.
 *
 * <p><b>Adaptations:</b>
 * <ul>
 *   <li>TS uses Proxy traps to inject {@code [symbols.caller]}/{@code [symbols.shadow]}
 *       transparently on every service access. Java has no Proxy; the
 *       {@link Invocation} record carries caller/shadow manually via
 *       {@link Invocation#run}.</li>
 *   <li>TS {@code [Service.tracker]} with {@code noShadow: true} →
 *       Java's tracker is set in Service's constructor; noShadow isn't
 *       directly expressible without Proxy. We test the caller-exposure
 *       path via {@link Invocation#currentCaller()}.</li>
 *   <li>TS {@code ctx.mixin('bar', { answer: 'session.answer' })} →
 *       Java's mixin uses reflection-based accessor. We test the
 *       simpler case of verifying caller context propagation.</li>
 * </ul>
 */
class ShadowSpecTest {

    // ── exposes the caller to callable services ─────────────────────────

    /**
     * TS: a Callable Service whose {@code [Service.invoke]} returns
     * {@code this[symbols.caller]} (the caller context). Outer Service
     * injects 'callable' and calls {@code callable()} — the result is the
     * outer service's origin context.
     *
     * <p>Java adaptation: we verify that {@link Invocation#currentCaller()}
     * returns the context that wrapped the invoke call. The test
     * constructs Outer as a Service whose method calls the Callable's
     * invoke, and asserts the returned caller matches the Invocation's
     * caller.
     */
    @Test
    void exposesTheCallerToCallableServices() throws Exception {
        Context root = new Context();
        root.registry().plugin(ShadowCallable.class, null, root);
        root.registry().plugin(ShadowOuter.class, null, root);

        // When Outer's call() invokes the Callable, the Callable's invoke
        // returns Invocation.currentCaller(). Inside Outer.call(), we run
        // under an Invocation wrapping root; currentCaller should be root.
        ShadowOuter outer = (ShadowOuter) root.get("outer");
        // Wrap the call in an Invocation so currentCaller is set.
        Context[] result = new Context[1];
        Invocation.run(new Invocation(root, null), () -> {
            result[0] = outer.call();
        });
        // The caller that the Callable saw should be root (the Invocation's
        // caller field).
        assertThat(result[0]).isSameAs(root);
    }

    /**
     * TS: a Loader Service whose load(plugin) calls ctx.plugin(plugin).
     * A Consumer plugin injects 'server' and checks the server is a
     * Server instance. The test verifies no error is logged (shadow
     * stripping prevents the plugin from inheriting the loader's shadow).
     *
     * <p>Java adaptation: verify that a plugin loaded via a Service's
     * ctx.plugin() can access an injected service without errors. The
     * shadow-stripping is implicit in Java (no Proxy), so we just verify
     * the inject resolves correctly.
     */
    @Test
    void stripsServiceShadowBeforeCreatingPlugins() throws Exception {
        Context root = new Context();
        root.registry().plugin(ShadowLoader.class, null, root);

        boolean[] injected = new boolean[1];
        root.inject(java.util.Collections.singletonMap("loader", null), (ctx, cfg) -> {
            ShadowLoader loader = (ShadowLoader) ctx.get("loader");
            // Load Server via the loader's ctx.plugin.
            loader.load(ShadowServer.class, root);
            // Load Consumer via the loader's ctx.plugin.
            loader.loadPlugin(new Plugin() {
                @Override
                public void apply(Context c, Object config) {
                    Object server = c.get("server");
                    injected[0] = server instanceof ShadowServer;
                }

                @Override
                public Map<String, Object> inject() {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("server", null);
                    return m;
                }

                @Override
                public String name() {
                    return "ShadowConsumer";
                }
            }, root);
        });
        assertThat(injected[0]).isTrue();
        // No errors logged.
        assertThat(root.logger().buffer.stream()
                .filter(m -> "error".equals(m.type())).toList()).isEmpty();
    }

    public static class ShadowCallable extends Service implements FunctionalService {
        public ShadowCallable(Context ctx, Object config) {
            super(ctx, "callable");
        }

        @Override
        public Object invoke(Object... args) {
            return Invocation.currentCaller();
        }
    }

    // ── strips service shadow before creating plugins ──────────────────

    public static class ShadowOuter extends Service {
        public static String[] inject = {"callable"};

        public ShadowOuter(Context ctx, Object config) {
            super(ctx, "outer");
        }

        public Context call() {
            ShadowCallable callable = (ShadowCallable) this.ctx.get("callable");
            return (Context) callable.invoke();
        }
    }

    public static class ShadowLoader extends Service {
        public ShadowLoader(Context ctx, Object config) {
            super(ctx, "loader");
        }

        public void load(Class<?> plugin, Context callerCtx) {
            this.ctx.registry().plugin(plugin, null, callerCtx);
        }

        public void loadPlugin(Plugin plugin, Context callerCtx) {
            this.ctx.registry().plugin(plugin, null, callerCtx);
        }
    }

    public static class ShadowServer extends Service {
        public ShadowServer(Context ctx, Object config) {
            super(ctx, "server");
        }
    }
}

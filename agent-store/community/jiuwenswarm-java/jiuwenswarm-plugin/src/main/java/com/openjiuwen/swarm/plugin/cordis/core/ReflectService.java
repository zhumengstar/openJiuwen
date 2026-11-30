package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

/**
 * TS {@code class ReflectService} — the service-resolution layer. In TS
 * it's a {@code ProxyHandler<Context>} that intercepts every property
 * access; in Java {@link Context} delegates to explicit {@code get}/{@code set}/
 * {@code has} methods here (SKILL §3.4, divergence #9).
 *
 * <p><b>Error strings preserved byte-identical</b> (asserted by
 * {@code reflect.spec.ts}):
 * <ul>
 *   <li>{@code cannot get property "X" without inject}</li>
 *   <li>{@code cannot set property "X" without provide}</li>
 *   <li>{@code service "X" has been registered at <fiber-name>}</li>
 *   <li>{@code cannot get required service "X" in inactive context}</li>
 * </ul>
 */
public final class ReflectService {

    public final Context ctx;

    /**
     * TS {@code store: Dict<Impl, symbol>} — keyed by isolation key.
     */
    public final Map<Object, Impl> store = new LinkedHashMap<>();
    /**
     * TS {@code props: Dict<Property>} — keyed by service name.
     */
    public final Map<String, Property> props = new LinkedHashMap<>();

    public ReflectService(Context ctx) {
        this.ctx = ctx;
        // Declare built-in services as plain service slots.
        declareService("reflect");
        declareService("fiber");
        declareService("registry");
        declareService("events");
        declareService("logger");

        // TS constructor: mixin the core service members onto ctx so that names
        // like "on", "emit", "plugin", "effect" resolve through accessors to the
        // owning service method.
        try {
            mixin("reflect", java.util.List.of("get", "set", "provide", "accessor", "mixin"), ctx);
            mixin("fiber", java.util.List.of("runtime", "effect"), ctx);
            mixin("registry", java.util.List.of("inject", "plugin"), ctx);
            mixin("events", java.util.List.of("on", "once", "parallel", "emit", "serial", "bail", "waterfall"), ctx);
        } catch (RuntimeException ignored) {
            // Root fiber effects are eager; accessor registration cannot fail here.
        }
    }

    private static boolean isSpecialProperty(String name) {
        if (name == null || name.isEmpty()) return true;
        if ("prototype".equals(name) || "then".equals(name)) return true;
        if (name.charAt(0) == '_') return true;
        // TS: parseInt(prop).toString() === prop — "1", "007"? no ("7" !== "007"),
        // "1.5" no ("1" !== "1.5"), " 1" no (leading space parsed but string differs).
        try {
            String normalized = Integer.toString(Integer.parseInt(name.trim()));
            return normalized.equals(name);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    // ── isSpecialProperty (TS handler bypass) ──────────────────────────

    private static Object readField(Object target, String name) {
        try {
            java.lang.reflect.Field f = findField(target.getClass(), name);
            if (f != null) {
                f.setAccessible(true);
                return f.get(target);
            }
            java.lang.reflect.Method m = findGetter(target.getClass(), name);
            if (m != null) {
                m.setAccessible(true);
                return m.invoke(target);
            }
            // TS mixin: Reflect.get(service, key) returns the method itself (then
            // bound). Mirror that: return a bound invoker for any matching method.
            for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
                for (java.lang.reflect.Method mm : c.getDeclaredMethods()) {
                    if (mm.getName().equals(name) && !mm.isSynthetic()) {
                        mm.setAccessible(true);
                        return new BoundMethodInvoker(target, mm);
                    }
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    // ── the four Context-delegated operations ──────────────────────────

    private static boolean writeField(Object target, String name, Object value) {
        try {
            java.lang.reflect.Field f = findField(target.getClass(), name);
            if (f != null) {
                f.setAccessible(true);
                f.set(target, value);
                return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static java.lang.reflect.Field findField(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static java.lang.reflect.Method findGetter(Class<?> type, String name) {
        String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (var m : c.getDeclaredMethods()) {
                if (m.getName().equals(getter) && m.getParameterCount() == 0) return m;
                if (m.getName().equals(name) && m.getParameterCount() == 0) return m;
            }
        }
        return null;
    }

    private void declareService(String name) {
        props.put(name, new Property.Service());
    }

    /**
     * TS {@code handler.get} — resolve a service for {@code callerCtx}.
     * Strict mode (default) throws {@code cannot get property "X" without inject}.
     */
    public Object get(String name, boolean strict, Context callerCtx) {
        // Special-property bypass: symbol / reserved / numeric / leading-underscore.
        if (isSpecialProperty(name)) return null;

        Property def = props.get(name);
        if (def instanceof Property.Accessor accessor) {
            Object receiver = Invocation.currentCaller();
            return accessor.get().apply(callerCtx, receiver, "cannot get property \"" + name + "\" without inject");
        }

        Fiber callerFiber = callerCtx.fiber();

        // Root fiber path (TS line 79): if (!ctx.fiber.runtime) return ctx.reflect.get(prop, false)
        // — returns undefined (null) on the root when no provider exists.
        if (callerFiber.runtime == null) {
            return getImpl(name, false, callerCtx) == null ? null : getImpl(name, false, callerCtx).value();
        }

        // Plugin-fiber path (TS lines 80-94): resolve through the internal/get
        // waterfall — listeners may replace the resolution by returning a value;
        // calling next() runs the built-in fiber-chain walk below.
        String error = "cannot get property \"" + name + "\" without inject";
        return callerCtx.events().waterfall(callerCtx, "internal/get", callerCtx, name,
                error, (com.openjiuwen.swarm.plugin.cordis.core.Listener) args -> {
                    // TS inner logic (runs after hooks call next()); the inner itself
                    // is terminal — it never calls next() again.
                    Object isolateKey = callerCtx.isolate.get(name);
                    Context shadowCtx = Invocation.currentShadow();
                    Fiber fiber = (shadowCtx != null ? shadowCtx : callerCtx).fiber();
                    while (true) {
                        Impl impl = fiber.store != null ? fiber.store.get(name) : null;
                        if (impl != null) return impl.value();
                        if (fiber.inject.containsKey(name)) {
                            throw new RuntimeException("cannot get required service \"" + name + "\" in inactive context");
                        }
                        if (fiber.runtime == null) {
                            throw new RuntimeException(error);
                        }
                        Object parentKey = fiber.parent.isolate.get(name);
                        if (!java.util.Objects.equals(parentKey, isolateKey)) {
                            throw new RuntimeException(error);
                        }
                        fiber = fiber.parent.fiber();
                    }
                });
    }

    /**
     * TS {@code handler.has} — true when the name is an own/inherited context
     * property or a declared reflect property (service slot or accessor).
     * Special properties bypass reflection and consult the raw context only.
     */
    public boolean has(String name, Context callerCtx) {
        if (isSpecialProperty(name)) return false;
        if (callerCtx.metaInherit(name) != null) return true;
        return props.containsKey(name);
    }

    /**
     * TS {@code _getImpl(name, strict)}.
     */
    Impl getImpl(String name, boolean strict, Context callerCtx) {
        Object key = callerCtx.isolate.get(name);
        Impl impl = key == null ? null : store.get(key);
        if (impl == null) return null;
        if (strict && impl.fiber().state != FiberState.ACTIVE) return null;
        return impl;
    }

    // ── accessor / mixin ───────────────────────────────────────────────

    /**
     * TS {@code set(name, value, error)}. Throws
     * {@code cannot set property "X" without provide} if no Impl exists,
     * or {@code cannot set property "X" in multiple fibers} if the impl's
     * fiber isn't the caller's.
     */
    public boolean set(String name, Object value, Context callerCtx) {
        Property def = props.get(name);
        if (def instanceof Property.Accessor accessor) {
            if (accessor.set() == null) return false;
            Object receiver = Invocation.currentCaller();
            Boolean result = accessor.set().apply(callerCtx, receiver, value,
                    "cannot set property \"" + name + "\" without provide");
            return result != null && result;
        }
        if (def == null) {
            // TS ctx.reflect.set (the mixin'd method): no impl → throw.
            throw new RuntimeException("cannot set property \"" + name + "\" without provide");
        }
        // Service slot: resolve through the internal/set waterfall (TS L118+).
        Object result = callerCtx.events().waterfall(callerCtx, "internal/set", callerCtx, name,
                value, "cannot set property \"" + name + "\" without provide",
                (com.openjiuwen.swarm.plugin.cordis.core.Listener) args -> rawSet(name, value, callerCtx));
        return Boolean.TRUE.equals(result);
    }

    /**
     * The built-in service write (TS {@code ctx.reflect.set} inner logic).
     */
    private boolean rawSet(String name, Object value, Context callerCtx) {
        Object key = callerCtx.isolate.get(name);
        Impl impl = key == null ? null : store.get(key);
        if (impl == null) {
            throw new RuntimeException("cannot set property \"" + name + "\" without provide");
        }
        if (impl.fiber() != callerCtx.fiber()) {
            throw new RuntimeException("cannot set property \"" + name + "\" in multiple fibers");
        }
        Impl updated = new Impl(impl.name(), impl.fiber(), value, impl.check());
        store.put(key, updated);
        if (impl.fiber().store != null) impl.fiber().store.put(name, updated);
        return true;
    }

    /**
     * TS {@code provide(name, value, check)}. Registers an {@link Impl} under
     * the isolation key, fires {@code internal/service} to dependents, returns
     * a disposer. Throws {@code service "X" has been registered at <name>} on
     * double-provide.
     */
    public AsyncDisposable provide(String name, Object value, Supplier<Boolean> check, Context callerCtx) {
        return callerCtx.fiber().effect(() -> {
            Property existing = props.get(name);
            if (existing == null) {
                props.put(name, new Property.Service());
            } else if (!(existing instanceof Property.Service)) {
                throw new RuntimeException("property \"" + name + "\" is already declared as accessor");
            }
            props.put(name, new Property.Service());

            // root.isolate[name] ??= Symbol(name) — create a stable key.
            Object rootKey = callerCtx.root.isolate.get(name);
            if (rootKey == null) {
                rootKey = "cordis:" + name;
                callerCtx.root.isolate.put(name, rootKey);
            }
            Object key = callerCtx.isolate.get(name);
            if (key == null) key = rootKey;
            final Object finalKey = key;
            Impl impl = new Impl(name, callerCtx.fiber(), value, check);
            if (store.containsKey(finalKey)) {
                Impl prior = store.get(finalKey);
                throw new RuntimeException("service \"" + name + "\" has been registered at <"
                        + prior.fiber().name() + ">");
            }
            store.put(finalKey, impl);
            if (callerCtx.fiber().store == null) callerCtx.fiber().store = new LinkedHashMap<>();
            callerCtx.fiber().store.put(name, impl);
            if (callerCtx.fiber().state == FiberState.ACTIVE) {
                notify(List.of(name), null);
            }
            final Fiber ownerFiber = callerCtx.fiber();
            return (Disposable<java.util.concurrent.CompletableFuture<Void>>) () -> {
                store.remove(finalKey);
                List<Fiber> fibers = notify(List.of(name), null);
                java.util.concurrent.CompletableFuture.allOf(
                                fibers.stream().map(Fiber::await).toArray(java.util.concurrent.CompletableFuture[]::new))
                        .whenComplete((v, err) -> {
                            if (ownerFiber.store != null) ownerFiber.store.remove(name);
                        });
                return java.util.concurrent.CompletableFuture.completedFuture(null);
            };
        }, "ctx.provide(" + name + ")");
    }

    /**
     * TS {@code notify(names, filter)} — walk the registry's fibers, refresh
     * those whose inject covers any of {@code names}, and emit
     * {@code internal/service} for each changed name.
     */
    public List<Fiber> notify(List<String> names, BiPredicate<Context, String> filter) {
        List<Fiber> fibers = new ArrayList<>();
        for (Plugin.Runtime runtime : ctx.registry().values()) {
            for (Fiber fiber : runtime.fibers()) {
                boolean hasUpdate = false;
                for (String name : names) {
                    if (!fiber.inject.containsKey(name)) continue;
                    if (filter != null && !filter.test(fiber.ctx, name)) continue;
                    hasUpdate = true;
                    fiber._checkImpl(name);
                }
                if (!hasUpdate) continue;
                fiber._refresh();
                fibers.add(fiber);
            }
        }
        for (String name : names) {
            Impl impl = getImpl(name, false, ctx);
            Object value = impl == null ? null : impl.value();
            ctx.events().emit(null, "internal/service", name, value);
        }
        return fibers;
    }

    public AsyncDisposable accessor(String name, Property.Accessor options, Context callerCtx) {
        return callerCtx.fiber().effect(() -> {
            if (props.containsKey(name)) {
                Property existing = props.get(name);
                throw new RuntimeException("property \"" + name + "\" is already declared as "
                        + (existing instanceof Property.Accessor ? "accessor" : "service"));
            }
            props.put(name, options);
            return (Disposable<Void>) () -> {
                props.remove(name);
                return null;
            };
        }, "ctx.accessor(" + name + ")");
    }

    /**
     * TS {@code mixin(source, mixins)} — register an accessor per mixed-in
     * key that routes {@code ctx.<key>} → {@code ctx.get(source).<key>}.
     */
    public AsyncDisposable mixin(String source, List<String> mixins, Context callerCtx) {
        List<AsyncDisposable> disposables = new ArrayList<>();
        for (String key : mixins) {
            final String k = key;
            Property.Accessor accessor = new Property.Accessor(
                    (thisCtx, receiver, errMsg) -> {
                        Object service = thisCtx.get(source, false);
                        if (service == null) return null;
                        return readField(service, k);
                    },
                    (thisCtx, receiver, value, errMsg) -> {
                        Object service = thisCtx.get(source, false);
                        if (service == null) return false;
                        return writeField(service, k, value);
                    }
            );
            disposables.add(accessor(key, accessor, callerCtx));
        }
        final List<AsyncDisposable> captured = disposables;
        return new AsyncDisposable() {
            @Override
            public java.util.concurrent.CompletableFuture<Void> get() {
                return java.util.concurrent.CompletableFuture.allOf(
                        captured.stream().map(AsyncDisposable::get)
                                .toArray(java.util.concurrent.CompletableFuture[]::new));
            }
        };
    }

    /**
     * A mixed-out service method: callable via its {@code run(Object...)}
     * method, mirroring TS handing out the (bound) function value.
     */
    public static final class BoundMethodInvoker {
        private final Object target;
        private final java.lang.reflect.Method method;

        BoundMethodInvoker(Object target, java.lang.reflect.Method method) {
            this.target = target;
            this.method = method;
        }

        /**
         * Invoke the bound method with the given arguments.
         */
        public Object run(Object... args) {
            try {
                return method.invoke(target, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException re) throw re;
                throw new RuntimeException(cause);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public String toString() {
            return method.getName() + " (bound)";
        }
    }
}

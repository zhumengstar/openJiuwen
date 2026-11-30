package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

/**
 * TS {@code class RegistryService}. Maps {@code Map<Function, Plugin.Runtime>}
 * cleanly to {@code Map<Object, Runtime>} in Java (SKILL §3.5). The three
 * plugin shapes collapse to {@link Plugin} instances or {@link Class} objects.
 */
public final class RegistryService {

    public final Context ctx;
    private final AtomicInteger _counter = new AtomicInteger();
    private final Map<Object, Plugin.Runtime> _internal = new LinkedHashMap<>();

    public RegistryService(Context ctx) {
        this.ctx = ctx;
    }

    public int counter() {
        return _counter.incrementAndGet();
    }

    public int size() {
        return _internal.size();
    }

    /**
     * TS {@code resolve(plugin)} — extract the callback key.
     */
    public Object resolve(Object plugin) {
        if (plugin == null) return null;
        if (plugin instanceof Plugin p) return p;
        if (plugin instanceof Class<?> cls) return cls;
        return null;
    }

    public Plugin.Runtime get(Object plugin) {
        Object key = resolve(plugin);
        return key == null ? null : _internal.get(key);
    }

    public boolean has(Object plugin) {
        Object key = resolve(plugin);
        return key != null && _internal.containsKey(key);
    }

    public Plugin.Runtime delete(Object plugin) {
        Object key = resolve(plugin);
        Plugin.Runtime runtime = key == null ? null : _internal.get(key);
        if (runtime == null) return null;
        _internal.remove(key);
        for (Fiber fiber : runtime.fibers()) {
            fiber.dispose.get();
        }
        return runtime;
    }

    public java.util.Set<Object> keys() {
        return _internal.keySet();
    }

    public java.util.Collection<Plugin.Runtime> values() {
        return _internal.values();
    }

    /**
     * TS {@code inject(inject, callback)} — register a synthetic plugin with
     * the given inject map and an apply callback.
     */
    public Fiber inject(Map<String, Object> inject, java.util.function.BiConsumer<Context, Object> callback, Context callerCtx) {
        return inject(inject, (ctx, cfg) -> {
            callback.accept(ctx, cfg);
            return null;
        }, callerCtx);
    }

    /**
     * TS {@code ctx.inject(deps, callback)} where the callback returns the
     * effect (a promise of a disposer, etc.) that the fiber awaits/collects.
     */
    public Fiber inject(Map<String, Object> inject,
                        java.util.function.BiFunction<Context, Object, Object> callback,
                        Context callerCtx) {
        Plugin synthetic = new Plugin() {
            @Override
            public void apply(Context ctx, Object config) {
                callback.apply(ctx, config);
            }

            @Override
            public Object applyEffect(Context ctx, Object config) {
                return callback.apply(ctx, config);
            }

            @Override
            public String name() {
                return null;
            }

            @Override
            public Map<String, Object> inject() {
                return inject;
            }
        };
        return plugin(synthetic, null, callerCtx);
    }

    /**
     * TS {@code plugin(plugin, config, getOuterStack)}. Validates the plugin,
     * creates / reuses its {@link Plugin.Runtime}, builds a {@link Fiber}, and
     * returns a {@link Fiber} (the TS {@code wrapped.then = ...} PromiseLike is
     * a plain {@link Fiber#await()}).
     */
    public Fiber plugin(Object plugin, Object config, Context callerCtx) {
        Object callback = resolve(plugin);
        if (callback == null) {
            throw new RuntimeException("invalid plugin, expect function or object "
                    + "with an \"apply\" method, received "
                    + (plugin == null ? "undefined" : plugin.getClass().getName()));
        }
        callerCtx.fiber().assertActive();

        Plugin.Runtime runtime = _internal.get(callback);
        if (runtime == null) {
            String name = nameOf(plugin);
            BiFunction<Context, Object, Object> invoker = makeInvoker(plugin);
            ConfigSchema schema = plugin instanceof Plugin p ? p.configSchema() : null;
            runtime = new Plugin.Runtime(name, new DisposableList<>(), callback, invoker, schema);
            _internal.put(callback, runtime);
        }

        // TS line 207: Inject.resolve(plugin.inject). For Plugin instances, read
        // the inject() method. For Class-form plugins, read the static `inject`
        // field (TS `static inject = [...]` or `static inject = {...}`). The field
        // may be a String[] (→ null values) or a Map (→ values preserved).
        Map<String, Object> inject;
        if (plugin instanceof Plugin p) {
            inject = p.inject();
        } else if (plugin instanceof Class<?> cls) {
            inject = readStaticInject(cls);
        } else {
            inject = null;
        }
        Map<String, Object> resolvedInject = Inject.resolve(inject);
        Fiber fiber = new Fiber(callerCtx, config, resolvedInject, runtime, java.util.List::of);
        return fiber;
    }

    /**
     * Read the static {@code inject} field on a Class-form plugin (TS
     * {@code static inject = ['qux']} or {@code static inject = { foo: 1 }}).
     * Returns a map where array entries map to null, and object entries
     * preserve their values.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> readStaticInject(Class<?> cls) {
        try {
            java.lang.reflect.Field f = null;
            Class<?> c = cls;
            while (c != null && f == null) {
                try {
                    f = c.getDeclaredField("inject");
                } catch (NoSuchFieldException ignored) {
                    c = c.getSuperclass();
                }
            }
            if (f == null) return null;
            f.setAccessible(true);
            Object value = f.get(null);
            if (value == null) return null;
            Map<String, Object> result = new LinkedHashMap<>();
            if (value instanceof String[] arr) {
                for (String name : arr) result.put(name, null);
            } else if (value instanceof Object[] arr) {
                for (Object name : arr) result.put(String.valueOf(name), null);
            } else if (value instanceof Map<?, ?> m) {
                for (var e : m.entrySet()) result.put(String.valueOf(e.getKey()), e.getValue());
            } else if (value instanceof Iterable<?> it) {
                for (Object name : it) result.put(String.valueOf(name), null);
            }
            return result;
        } catch (Throwable t) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private BiFunction<Context, Object, Object> makeInvoker(Object plugin) {
        if (plugin instanceof Plugin p) {
            return (ctx, cfg) -> {
                try {
                    return p.applyEffect(ctx, cfg);
                } catch (Throwable t) {
                    if (t instanceof RuntimeException re) throw re;
                    throw new RuntimeException(t);
                }
            };
        }
        if (plugin instanceof Class<?> cls) {
            return (ctx, cfg) -> {
                try {
                    Object instance = cls.getDeclaredConstructor(Context.class, Object.class)
                            .newInstance(ctx, cfg);
                    // TS line 153-156: for constructor plugins, run init hooks then
                    // return the [symbols.init] result so _execute can collect it.
                    if (instance instanceof Service svc) {
                        return svc.initAsync();
                    }
                    if (instance instanceof PluginInit pi) {
                        return pi.init();
                    }
                    return instance;
                } catch (java.lang.reflect.InvocationTargetException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof RuntimeException re) throw re;
                    throw new RuntimeException(cause);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            };
        }
        return (ctx, cfg) -> null;
    }

    private String nameOf(Object plugin) {
        if (plugin instanceof Plugin p) {
            String n = p.name();
            if (n != null && !"apply".equals(n)) return n;
            return null;
        }
        if (plugin instanceof Class<?> cls) return cls.getSimpleName();
        return null;
    }
}

package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * TS {@code class Context}. The central abstraction of Cordis (SKILL §3.1).
 *
 * <p><b>The single biggest API divergence (divergence #1):</b> the TS
 * {@code Context} is a {@code Proxy} whose {@code get}/{@code set}/
 * {@code has} traps resolve services transparently — {@code ctx.foo}
 * resolves the {@code foo} service. Java cannot intercept plain field
 * access, so services are accessed via:
 * <ul>
 *   <li>{@link #get(String)} / {@link #set(String, Object)} — by name.</li>
 *   <li>typed accessors declared on {@code Context} for each built-in
 *       service: {@link #events()}, {@link #logger()}, {@link #reflect()},
 *       {@link #registry()}, {@link #fiber()}.</li>
 * </ul>
 *
 * <p><b>Prototype chain → parent-pointer graph.</b> The TS Context uses
 * {@code Object.create(proto)} to inherit from a parent context. The Java
 * Context holds an explicit {@link #parent} pointer; {@link #extend(Map)},
 * {@link #isolate(String, Object)}, {@link #intercept(String, Object)}
 * produce a child whose {@code isolate}/{@code intercept} maps shadow the
 * parent's (copy-on-write).
 *
 * <p><b>Error messages preserved verbatim</b> (asserted by
 * {@code reflect.spec.ts}).
 */
public class Context {

    public static final String EFFECT = Symbols.EFFECT;
    public static final String FILTER = Symbols.FILTER;
    public static final String ISOLATE = Symbols.ISOLATE;
    public static final String INTERCEPT = Symbols.INTERCEPT;
    public final Context parent;
    private final Map<String, Object> meta;
    public Map<String, Object> isolate;
    public Map<String, Object> intercept;
    public Context shadow;
    public Context root;
    public String baseUrl;
    private boolean isMarker = false;
    private Fiber fiber;
    private ReflectService reflect;
    private RegistryService registry;
    private EventsService events;
    private LoggerService logger;
    private Scheduler scheduler;

    /**
     * Construct the root context.
     */
    public Context() {
        this.parent = null;
        this.isolate = new LinkedHashMap<>();
        this.intercept = new LinkedHashMap<>();
        this.meta = new LinkedHashMap<>();
        this.root = this;
        this.baseUrl = null;
        this.isMarker = true;

        this.fiber = new Fiber(this, new LinkedHashMap<>(), new LinkedHashMap<>(), null,
                java.util.List::of);
        this.fiber._disposables.clear();

        this.reflect = new ReflectService(this);
        this.registry = new RegistryService(this);
        this.events = new EventsService(this);
        this.logger = new LoggerService(this);
    }

    /**
     * Construct a child context via {@code extend}/{@code isolate}/{@code intercept}.
     */
    private Context(Context parent, Map<String, Object> isolate,
                    Map<String, Object> intercept, Map<String, Object> meta,
                    Context shadow) {
        this.parent = parent;
        this.isolate = isolate;
        this.intercept = intercept;
        this.meta = meta;
        this.root = parent.root;
        this.baseUrl = parent.baseUrl;
        this.shadow = shadow;
        this.isMarker = true;
    }

    /**
     * TS {@code Context.is(value)} — instanceof override.
     */
    public static boolean is(Object value) {
        return value instanceof Context c && c.isMarker;
    }

    // ── public accessors (the ctx.foo() → typed-access divergence #1) ───

    public EventsService events() {
        return resolve(EventsService.class, "events");
    }

    public LoggerService logger() {
        return resolve(LoggerService.class, "logger");
    }

    public ReflectService reflect() {
        return resolve(ReflectService.class, "reflect");
    }

    public RegistryService registry() {
        return resolve(RegistryService.class, "registry");
    }

    /**
     * The current fiber (TS {@code ctx.fiber}). Walks the parent chain until
     * it finds a context whose {@code fiber} field (or {@code meta["fiber"]}
     * override) is set.
     */
    public Fiber fiber() {
        Context c = this;
        while (c != null) {
            if (c.meta.containsKey("fiber")) return (Fiber) c.meta.get("fiber");
            if (c.fiber != null) return c.fiber;
            c = c.parent;
        }
        throw new CordisError(CordisError.Code.INACTIVE_EFFECT);
    }

    /**
     * The scheduler (defaults to a {@link Scheduler.RealScheduler}).
     */
    public Scheduler scheduler() {
        Context c = this;
        while (c != null) {
            if (c.scheduler != null) return c.scheduler;
            if (c.meta.containsKey("scheduler")) return (Scheduler) c.meta.get("scheduler");
            c = c.parent;
        }
        if (scheduler == null) scheduler = new Scheduler.RealScheduler();
        return scheduler;
    }

    /**
     * Set the scheduler (used by tests to inject a {@link FakeScheduler}).
     */
    public void setScheduler(Scheduler s) {
        this.scheduler = s;
    }

    // ── service resolution (TS ctx.get / ctx.set / ctx.provide) ────────

    public Object get(String name) {
        return get(name, true);
    }

    /**
     * TS {@code prop in ctx} via the reflect layer — true when {@code name}
     * is a declared service/accessor or a context meta key.
     */
    public boolean has(String name) {
        return reflect().has(name, this);
    }

    /**
     * Write a raw meta key on THIS context (bypasses the reflect layer).
     */
    public void metaSet(String key, Object value) {
        meta.put(key, value);
    }

    public Object get(String name, boolean strict) {
        // TS handler.get: Reflect.has(target, prop) is checked FIRST — the core
        // service slots are own properties of the root context. Mirror that by
        // serving the built-in service fields before the reflect resolution.
        Object builtin = builtinService(name);
        if (builtin != null) return builtin;
        return reflect().get(name, strict, this);
    }

    private Object builtinService(String name) {
        // TS: the core services are own properties of the ROOT context and
        // inherited by children via the prototype chain — walk the parent chain.
        for (Context c = this; c != null; c = c.parent) {
            Object v = switch (name) {
                case "events" -> c.events;
                case "logger" -> c.logger;
                case "reflect" -> c.reflect;
                case "registry" -> c.registry;
                default -> null;
            };
            if (v != null) return v;
        }
        return null;
    }

    public AsyncDisposable provide(String name) {
        return reflect().provide(name, null, null, this);
    }

    public AsyncDisposable provide(String name, Object value) {
        return reflect().provide(name, value, null, this);
    }

    public void set(String name, Object value) {
        reflect().set(name, value, this);
    }

    /**
     * TS {@code ctx.loader} — the loader service registered by
     * {@link com.openjiuwen.swarm.plugin.cordis.plugin.loader.Loader}. Returns {@code null} if no
     * loader is registered (e.g. in tests that don't use the loader).
     */
    public com.openjiuwen.swarm.plugin.cordis.plugin.loader.Loader loader() {
        Object v = get("loader", false);
        return v instanceof com.openjiuwen.swarm.plugin.cordis.plugin.loader.Loader l ? l : null;
    }

    public AsyncDisposable mixin(String source, java.util.List<String> mixins) {
        return reflect().mixin(source, mixins, this);
    }

    public AsyncDisposable accessor(String name, Property.Accessor options) {
        return reflect().accessor(name, options, this);
    }

    /**
     * TS {@code ctx.effect(execute, label)} — register a scoped effect on the
     * current fiber. Delegates to {@link Fiber#effect}.
     */
    public AsyncDisposable effect(java.util.function.Supplier<Object> execute, String label) {
        return fiber().effect(execute, label);
    }

    // ── prototype-chain operations (TS extend / isolate / intercept) ───

    public Context extend(Map<String, Object> meta) {
        Map<String, Object> childMeta = meta == null || meta.isEmpty()
                ? new LinkedHashMap<>() : new LinkedHashMap<>(meta);
        return new Context(this, this.isolate, this.intercept, childMeta, this.shadow);
    }

    /**
     * Attach a {@link Filterable} (TS {@code extend(meta)} where meta is a
     * Filter). The child context is filterable; subsequent event dispatches
     * consult the attached filter via {@link #filter()}.
     */
    public Context extend(Filterable filter) {
        Map<String, Object> childMeta = new LinkedHashMap<>();
        childMeta.put(Symbols.FILTER, filter);
        return new Context(this, this.isolate, this.intercept, childMeta, this.shadow);
    }

    /**
     * Walk the parent chain looking for an attached {@link Filterable}.
     * Returns null if no filter is attached.
     */
    public Filterable filter() {
        Context c = this;
        while (c != null) {
            Object f = c.meta.get(Symbols.FILTER);
            if (f instanceof Filterable filt) return filt;
            c = c.parent;
        }
        return null;
    }

    /**
     * Read a value from this context's meta map. Returns {@code null} if
     * the key is not set on this context (does NOT walk the parent
     * chain — use {@link #metaInherit(String)} for that).
     */
    public Object meta(String key) {
        return meta.get(key);
    }

    /**
     * Walk the parent chain looking for a meta key, like TS
     * {@code ctx[key]} when {@code key} is a symbol in the context's
     * prototype chain. Returns the first non-null hit, or {@code null}.
     */
    public Object metaInherit(String key) {
        Context c = this;
        while (c != null) {
            Object v = c.meta.get(key);
            if (v != null) return v;
            c = c.parent;
        }
        return null;
    }

    public Context isolate(String name, Object label) {
        Map<String, Object> childIsolate = new LinkedHashMap<>(this.isolate);
        childIsolate.put(name, label != null ? label : new Object());
        return new Context(this, childIsolate, this.intercept, new LinkedHashMap<>(), this.shadow);
    }

    public Context isolate(String name) {
        return isolate(name, null);
    }

    public Context intercept(String name, Object config) {
        Map<String, Object> childIntercept = new LinkedHashMap<>(this.intercept);
        childIntercept.put(name, config);
        return new Context(this, this.isolate, childIntercept, new LinkedHashMap<>(), this.shadow);
    }

    // ── event-bus passthrough ──────────────────────────────────────────

    /**
     * TS {@code ctx.on(name, listener)} — listeners may return a bail value.
     */
    public AsyncDisposable on(String name, Listener listener) {
        return events().on(name, listener, null, this);
    }

    public AsyncDisposable on(String name, Listener listener, EventOptions options) {
        return events().on(name, listener, options, this);
    }

    public AsyncDisposable once(String name, Listener listener) {
        return events().once(name, listener, null, this);
    }

    public void emit(String name, Object... args) {
        events().emit(null, name, args);
    }

    public void emit(Object thisArg, String name, Object... args) {
        events().emit(thisArg, name, args);
    }

    public CompletableFuture<Void> parallel(String name, Object... args) {
        return events().parallel(null, name, args);
    }

    public CompletableFuture<Void> parallel(Object thisArg, String name, Object... args) {
        return events().parallel(thisArg, name, args);
    }

    public CompletableFuture<Object> serial(String name, Object... args) {
        return events().serial(null, name, args);
    }

    public CompletableFuture<Object> serial(Object thisArg, String name, Object... args) {
        return events().serial(thisArg, name, args);
    }

    public Object bail(String name, Object... args) {
        return events().bail(null, name, args);
    }

    public Object bail(Object thisArg, String name, Object... args) {
        return events().bail(thisArg, name, args);
    }

    public Object waterfall(String name, Object... args) {
        return events().waterfall(null, name, args);
    }

    // ── registry passthrough ───────────────────────────────────────────

    public Fiber inject(Map<String, Object> inject, java.util.function.BiConsumer<Context, Object> callback) {
        return registry().inject(inject, callback, this);
    }

    /**
     * TS {@code ctx.inject(deps, callback)} where the callback returns the
     * effect (a promise of a disposer, etc.) that the fiber awaits/collects.
     */
    public Fiber inject(Map<String, Object> inject,
                        java.util.function.BiFunction<Context, Object, Object> callback) {
        return registry().inject(inject, callback, this);
    }

    public Fiber plugin(Plugin plugin, Object config) {
        return registry().plugin(plugin, config, this);
    }

    // ── toString (TS inspect.custom) ───────────────────────────────────

    @Override
    public String toString() {
        return "Context <" + fiber().name() + ">";
    }

    // ── internal helpers ───────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private <T> T resolve(Class<T> type, String fieldName) {
        Context c = this;
        while (c != null) {
            if (c.meta.containsKey(fieldName)) {
                Object v = c.meta.get(fieldName);
                if (v != null) return type.cast(v);
            }
            T s = c.localService(type, fieldName);
            if (s != null) return s;
            c = c.parent;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private <T> T localService(Class<T> type, String fieldName) {
        return switch (fieldName) {
            case "events" -> (T) this.events;
            case "logger" -> (T) this.logger;
            case "reflect" -> (T) this.reflect;
            case "registry" -> (T) this.registry;
            default -> null;
        };
    }

    void setFiber(Fiber fiber) {
        this.fiber = fiber;
    }

    /**
     * TS {@code Context.filter} — the thisArg-based event filter. A
     * {@code Session} thisArg implements {@code [Context.filter](ctx)} to
     * decide which hooks fire. In Java the filter is a
     * {@link java.util.function.Predicate} stashed on the thisArg.
     */
    public interface Filterable {
        java.util.function.Predicate<Context> cordisFilter();
    }
}

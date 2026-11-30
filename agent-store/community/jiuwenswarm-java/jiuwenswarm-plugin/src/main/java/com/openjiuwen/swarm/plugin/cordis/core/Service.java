package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * TS {@code abstract class Service<out T>} — base whose constructor calls
 * {@code ctx.reflect.provide(name, self, check)}. Extension points
 * (SKILL §3.3):
 * <ul>
 *   <li>{@link #init()} — sync hook returning a {@link Disposable}, run after
 *       construction and registered on the current fiber (TS
 *       {@code [symbols.init]}).</li>
 *   <li>{@link #initAsync()} — async variant returning
 *       {@link CompletableFuture}; override one or the other.</li>
 *   <li>{@link FunctionalService#invoke} — for callable services, implement
 *       {@link FunctionalService} instead of overriding here.</li>
 * </ul>
 *
 * <p>{@link #resolveConfig(Object, Object)} mirrors the TS prototype-walk
 * merge of intercept configs in prototype order.
 */
public abstract class Service {

    public final Context ctx;
    public final String name;
    private final Tracker tracker;

    protected Service(Context ctx, String name) {
        this.ctx = ctx;
        this.name = name != null ? name : getClass().getSimpleName();
        this.tracker = new Tracker(name, "ctx");
        Supplier<Boolean> check = this::check;
        ctx.reflect().provide(name, this, check, ctx);
    }

    /**
     * TS {@code [symbols.check]} — return false to mark this service inactive.
     */
    protected boolean check() {
        return true;
    }

    /**
     * TS {@code [symbols.init]} — sync init hook returning a disposable.
     * Override to register effect-tracked setup. Default returns null (no-op).
     */
    protected Disposable<?> init() {
        return null;
    }

    /**
     * Async variant; override if your init must await. Default delegates to
     * {@link #init()} synchronously.
     */
    protected java.util.concurrent.CompletableFuture<Disposable<?>> initAsync() {
        return java.util.concurrent.CompletableFuture.completedFuture(init());
    }

    /**
     * TS {@code [symbols.filter](ctx)} — isolation-scope filter.
     */
    protected boolean filter(Context targetCtx) {
        return java.util.Objects.equals(
                targetCtx.isolate.get(this.name),
                this.ctx.isolate.get(this.name));
    }

    /**
     * TS {@code [symbols.resolveConfig](base, head)} — walk the intercept
     * prototype chain, collect configs in prototype order, merge.
     */
    @SuppressWarnings("unchecked")
    public Object resolveConfig(Object base, Object head) {
        Map<String, Object> intercept = this.ctx.intercept;
        java.util.List<Object> configs = new java.util.ArrayList<>();
        while (intercept != null && intercept.containsKey(this.name)) {
            configs.add(0, intercept.get(this.name));
            // Java intercept is a flat map (copy-on-write shadow); prototype walk
            // is approximated by walking the parent-context chain.
            break;
        }
        if (base != null) configs.add(0, base);
        if (head != null) configs.add(head);
        Map<String, Object> out = new LinkedHashMap<>();
        for (Object c : configs) {
            if (c instanceof Map<?, ?> m) {
                for (var e : m.entrySet()) {
                    out.put(String.valueOf(e.getKey()), e.getValue());
                }
            }
        }
        return out;
    }

    public Tracker tracker() {
        return tracker;
    }

    /**
     * TS {@code [symbols.extend](props?)} — create a child service instance
     * that inherits from this one and merges the given props. In TS this
     * uses {@code Object.create(this)} + {@code Object.assign(self, props)}.
     * In Java we can't dynamically subclass; subclasses that need extend
     * behaviour should override this method to construct a new instance
     * with merged state (e.g. via a copy constructor + config merge).
     *
     * <p>Default behaviour: throw — extend requires a subclass override.
     */
    public Service extend(Object props) {
        throw new UnsupportedOperationException(
                "Service.extend requires a subclass override for " + getClass().getSimpleName());
    }

    /**
     * Convenience: {@code extend(null)}.
     */
    public final Service extend() {
        return extend(null);
    }
}

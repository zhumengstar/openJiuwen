package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * TS {@code class EventsService}. The event bus (SKILL §3.6).
 *
 * <p>Key behaviors preserved verbatim (vendor events.ts):
 * <ul>
 *   <li>{@link #parallel} uses {@code Promise.allSettled} semantics and throws
 *       {@link AggregateException} carrying <em>all</em> rejection reasons.</li>
 *   <li>{@link #serial} awaits listeners in order and stops at the first bail
 *       value, returning it.</li>
 *   <li>{@link #bail} runs listeners synchronously and returns the first bail
 *       value ({@code value !== null && value !== false && value !== undefined}).</li>
 *   <li>{@link #waterfall} composes listeners around the trailing {@code next}
 *       continuation; a listener that does not call {@code next} vetoes the
 *       rest of the chain including the built-in behavior, and the dispatch
 *       returns the outermost listener's return value.</li>
 *   <li>{@code internal/listener} special-casing of {@code internal/update}
 *       (per-fiber hook list, prepended global hook).</li>
 *   <li>thisArg-based filtering: the thisArg (any object) may carry a
 *       {@link Context.Filterable} contract — in the vendor TS it is read via
 *       {@code thisArg?.[Context.filter]}; here the thisArg itself implements
 *       {@code Filterable} (the {@code Session} test shape).</li>
 * </ul>
 *
 * <p><b>Concurrency (§4.4):</b> {@code _hooks} uses a
 * {@link CopyOnWriteArrayList} per event name.
 */
public final class EventsService {

    final Map<String, CopyOnWriteArrayList<Hook>> _hooks = new ConcurrentHashMap<>();
    private final Context ctx;

    public EventsService(Context ctx) {
        this.ctx = ctx;
        // internal/listener: when the registered event is 'internal/update' and
        // not global, push the listener onto this fiber's per-fiber hook list
        // (TS constructor first this.on block).
        registerInternal("internal/listener", args -> {
            String name = (String) args[0];
            Listener listener = (Listener) args[1];
            EventOptions options = (EventOptions) args[2];
            if ("internal/update".equals(name) && !options.global()) {
                DisposableList<Listener> hooks =
                        ctx.fiber()._hooks.computeIfAbsent("internal/update", k -> new DisposableList<>());
                if (options.prepend()) hooks.unshift(listener);
                else hooks.push(listener);
            }
            return null;
        }, EventOptions.DEFAULT);

        // internal/update (global, prepended): chains per-fiber hooks with the
        // inner callback (TS constructor second this.on block).
        registerInternal("internal/update", args -> {
            Object config = args[0];
            boolean noSave = args.length > 1 && Boolean.TRUE.equals(args[1]);
            Listener next = (Listener) args[2];
            DisposableList<Listener> fiberHooks = ctx.fiber()._hooks.get("internal/update");
            List<Listener> cbs = fiberHooks == null ? List.of() : fiberHooks.toList();
            return chainUpdate(cbs, config, noSave, next, 0);
        }, EventOptions.globalPrepend());
    }

    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while (cur instanceof java.util.concurrent.CompletionException ce && ce.getCause() != null) {
            cur = ce.getCause();
        }
        return cur;
    }

    /**
     * Copy {@code callArgs} with {@code next} appended as the trailing arg.
     */
    private static Object[] withNext(Object[] callArgs, Listener next) {
        Object[] out = new Object[callArgs.length + 1];
        System.arraycopy(callArgs, 0, out, 0, callArgs.length);
        out[callArgs.length] = next;
        return out;
    }

    // ── dispatch resolution (TS dispatch) ───────────────────────────────

    /**
     * TS {@code isBailed(value)} — false for null, false, undefined.
     */
    static boolean isBailed(Object value) {
        return value != null && !(value instanceof Boolean b && !b);
    }

    private Object chainUpdate(List<Listener> cbs, Object config, boolean noSave,
                               Listener next, int idx) {
        Listener cb = idx < cbs.size() ? cbs.get(idx) : next;
        return cb.apply(new Object[]{config, noSave,
                (Listener) args2 -> chainUpdate(cbs, config, noSave, next, idx + 1)});
    }

    private void registerInternal(String name, Listener listener, EventOptions options) {
        CopyOnWriteArrayList<Hook> hooks = _hooks.computeIfAbsent(name, k -> new CopyOnWriteArrayList<>());
        Hook h = new Hook(ctx, listener, options);
        if (options.prepend()) hooks.add(0, h);
        else hooks.add(h);
    }

    // ── public dispatch API ─────────────────────────────────────────────

    /**
     * TS {@code dispatch(type, args)}: shift the thisArg (any object or
     * function — in Java any non-null first arg that is not the String event
     * name), shift the name, fire {@code internal/dispatch} for non-internal
     * events, then resolve and filter listeners.
     */
    private Resolved resolve(String type, Object[] args) {
        Object thisArg = null;
        int idx = 0;
        if (args.length > 0 && !(args[0] instanceof String)) {
            thisArg = args[0];
            idx = 1;
        }
        String name = (String) args[idx];
        Object[] rest = new Object[args.length - idx - 1];
        System.arraycopy(args, idx + 1, rest, 0, rest.length);

        if (!name.startsWith("internal/")) {
            emit(null, "internal/dispatch", type, name, rest, thisArg);
        }

        Predicate<Context> filter = null;
        if (thisArg instanceof Context.Filterable f) {
            filter = f.cordisFilter();
        }
        CopyOnWriteArrayList<Hook> hooks = _hooks.get(name);
        List<Listener> callbacks = new ArrayList<>();
        if (hooks != null) {
            for (Hook hook : hooks) {
                if (hook.isGlobal() || filter == null || filter.test(hook.ctx())) {
                    callbacks.add(bind(hook.callback(), thisArg));
                }
            }
        }
        return new Resolved(thisArg, callbacks, rest);
    }

    /**
     * Bind a hook callback so it receives the stripped args (thisArg + name
     * removed) with the thisArg installed as {@link Invocation#currentCaller()}
     * when it is a Context (TS binds {@code this} to the dispatch thisArg).
     */
    private Listener bind(Listener cb, Object thisArg) {
        return args -> Invocation.runWithThis(thisArg, () -> {
            if (thisArg instanceof Context ctx) {
                Invocation prev = Invocation.current();
                try {
                    Invocation.set(new Invocation(ctx, null));
                    return cb.apply(args);
                } finally {
                    Invocation.restore(prev);
                }
            }
            return cb.apply(args);
        });
    }

    /**
     * TS {@code parallel(...)} — start every listener (sync return or future),
     * await them all (allSettled), then aggregate every rejection into one
     * {@link AggregateException}. A listener that rejects synchronously does
     * not short-circuit the others.
     */
    public CompletableFuture<Void> parallel(Object thisArg, String name, Object... args) {
        Object[] full = prependThisArg(thisArg, name, args);
        Resolved r = resolve("emit", full);
        List<CompletableFuture<?>> settled = new ArrayList<>();
        for (Listener cb : r.callbacks) {
            Object result;
            try {
                result = cb.apply(r.rest);
            } catch (Throwable t) {
                settled.add(CompletableFuture.failedFuture(t));
                continue;
            }
            settled.add(result instanceof CompletableFuture<?> cf ? cf
                    : CompletableFuture.completedFuture(result));
        }
        CompletableFuture<Void> all = CompletableFuture.allOf(
                settled.toArray(new CompletableFuture[0]));
        return all.handle((v, err) -> {
            List<Throwable> errors = new ArrayList<>();
            for (CompletableFuture<?> f : settled) {
                if (f.isCompletedExceptionally()) {
                    try {
                        f.join();
                    } catch (Throwable t) {
                        errors.add(unwrap(t));
                    }
                }
            }
            if (errors.isEmpty()) return null;
            throw new AggregateException(errors);
        });
    }

    /**
     * TS {@code emit(...)} — fire-and-forget synchronous dispatch.
     */
    public void emit(Object thisArg, String name, Object... args) {
        Object[] full = prependThisArg(thisArg, name, args);
        Resolved r = resolve("emit", full);
        for (Listener cb : r.callbacks) {
            cb.apply(r.rest);
        }
    }

    /**
     * TS {@code serial(...)} — await each in order; stop at the first bail value.
     */
    public CompletableFuture<Object> serial(Object thisArg, String name, Object... args) {
        Object[] full = prependThisArg(thisArg, name, args);
        Resolved r = resolve("serial", full);
        return chainSerial(r.callbacks, r.rest, 0);
    }

    private CompletableFuture<Object> chainSerial(List<Listener> cbs, Object[] args, int idx) {
        if (idx >= cbs.size()) return CompletableFuture.completedFuture(null);
        try {
            Object result = cbs.get(idx).apply(args);
            if (isBailed(result)) return CompletableFuture.completedFuture(result);
            return chainSerial(cbs, args, idx + 1);
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(t);
        }
    }

    /**
     * TS {@code bail(...)} — synchronous stop-at-first-bail dispatch.
     */
    public Object bail(Object thisArg, String name, Object... args) {
        Object[] full = prependThisArg(thisArg, name, args);
        Resolved r = resolve("bail", full);
        for (Listener cb : r.callbacks) {
            Object result = cb.apply(r.rest);
            if (isBailed(result)) return result;
        }
        return null;
    }

    /**
     * TS {@code waterfall(...args)} — the last arg is the inner; each hook
     * receives {@code next} as the trailing arg and calls it to continue.
     * Early bail: if a hook doesn't call {@code next}, remaining hooks and the
     * inner are skipped. Returns the outermost listener's return value.
     */
    public Object waterfall(Object thisArg, String name, Object... args) {
        Object[] full = prependThisArg(thisArg, name, args);
        Resolved r = resolve("waterfall", full);
        Object[] rest = r.rest;
        if (rest.length == 0) return null;
        Listener inner = (Listener) rest[rest.length - 1];
        Object[] callArgs = new Object[rest.length - 1];
        System.arraycopy(rest, 0, callArgs, 0, callArgs.length);

        List<Listener> cbs = r.callbacks;
        // TS: const next = () => { const cb = cbs.shift() ?? inner; return cb(...args) }
        // — next is a shared shift-consumer: every call advances one hook; once the
        // hooks are exhausted it falls through to the built-in inner. A listener
        // that never calls next vetoes everything after it.
        int[] idx = {0};
        Listener next = new Listener() {
            @Override
            public Object apply(Object[] ignored) {
                Listener cb = idx[0] < cbs.size() ? cbs.get(idx[0]++) : inner;
                return cb.apply(withNext(callArgs, this));
            }
        };
        return next.apply(null);
    }

    // ── register / unregister / on / once ──────────────────────────────

    public AsyncDisposable on(String name, Consumer<Object[]> listener, EventOptions options, Context thisArgCtx) {
        return on(name, Listener.from(listener), options, thisArgCtx);
    }

    /**
     * TS {@code on(name, listener, options)} — register a listener owned by
     * the current fiber. Throws {@code CordisError('INACTIVE_EFFECT')} if the
     * fiber is already disposed.
     */
    public AsyncDisposable on(String name, Listener listener, EventOptions options, Context thisArgCtx) {
        final EventOptions opts = options != null ? options : EventOptions.DEFAULT;
        thisArgCtx.fiber().assertActive();

        // handle special events: internal/listener may replace registration
        Object bailResult = bail(thisArgCtx, "internal/listener", name, listener, opts);
        if (bailResult != null) return (AsyncDisposable) bailResult;

        CopyOnWriteArrayList<Hook> hooks = _hooks.computeIfAbsent(name, k -> new CopyOnWriteArrayList<>());
        Hook h = new Hook(thisArgCtx, listener, opts);
        String label = "ctx.on(" + name + ")";
        return thisArgCtx.fiber().effect(() -> {
            if (opts.prepend()) hooks.add(0, h);
            else hooks.add(h);
            return (Disposable<CompletableFuture<Void>>) () -> {
                hooks.remove(h);
                return null;
            };
        }, label);
    }

    public AsyncDisposable once(String name, Consumer<Object[]> listener, EventOptions options, Context thisArgCtx) {
        return once(name, Listener.from(listener), options, thisArgCtx);
    }

    /**
     * TS {@code once} — the listener disposes itself after its first call.
     */
    public AsyncDisposable once(String name, Listener listener, EventOptions options, Context thisArgCtx) {
        final AsyncDisposable[] disposer = new AsyncDisposable[1];
        Listener selfRemoving = args -> {
            try {
                listener.apply(args);
            } finally {
                if (disposer[0] != null) disposer[0].get().join();
            }
            return null;
        };
        disposer[0] = on(name, selfRemoving, options, thisArgCtx);
        return disposer[0];
    }

    // ── helpers ────────────────────────────────────────────────────────

    private Object[] prependThisArg(Object thisArg, String name, Object... args) {
        if (thisArg == null) {
            Object[] full = new Object[args.length + 1];
            full[0] = name;
            System.arraycopy(args, 0, full, 1, args.length);
            return full;
        }
        Object[] full = new Object[args.length + 2];
        full[0] = thisArg;
        full[1] = name;
        System.arraycopy(args, 0, full, 2, args.length);
        return full;
    }

    public Map<String, Integer> snapshot() {
        Map<String, Integer> out = new java.util.LinkedHashMap<>();
        for (var e : _hooks.entrySet()) {
            if (!e.getValue().isEmpty()) out.put(e.getKey(), e.getValue().size());
        }
        return out;
    }

    private record Resolved(Object thisArg, List<Listener> callbacks, Object[] rest) {
    }
}

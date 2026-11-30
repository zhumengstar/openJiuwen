package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * TS {@code class Fiber}. The lifecycle unit (SKILL §3.2). Hardest file;
 * most behavior-dense. Owns the plugin callback, the injected-service epoch,
 * the disposables list, the state machine, and the reload/unload inertia lock.
 *
 * <p><b>State machine:</b> {@link FiberState}
 * PENDING → LOADING → ACTIVE → FAILED/DISPOSED → UNLOADING.
 *
 * <p><b>Inertia lock (§4.4):</b> a single {@code volatile inertia} field
 * swapped under {@code synchronized(this)}. State-machine transitions chain
 * via {@code .thenCompose} (not threads).
 *
 * <p><b>Effect error routing (§3.2.1):</b> sync throw → propagate + roll back
 * already-collected disposables; async throw → swallow + log via
 * {@code ctx.logger().error} + resolve dispose cleanly. Already-collected
 * disposables run in reverse on disposal, universally. Remaining never runs
 * once the producer throws.
 *
 * <p><b>Critical:</b> the Fiber constructor for a plugin fiber calls
 * {@code parent.fiber().effect(callback, "ctx.plugin()")} <em>eagerly</em>
 * (mirroring TS line 170). This triggers {@code _refresh()} →
 * {@code _reload()} → the plugin's apply callback runs during construction.
 */
public final class Fiber {

    public final Context ctx;
    public final Supplier<CompletableFuture<Void>> dispose;
    public final Map<String, DisposableList<Listener>> _hooks = new LinkedHashMap<>();
    public final DisposableList<Disposable<?>> _disposables = new DisposableList<>();
    public final Plugin.Runtime runtime;
    public final Context parent;
    public final Map<String, Object> inject;
    private final EffectRunner _runner;
    public Long uid;  // null == disposed
    public Object config;
    /**
     * TS {@code _config} — the raw config, re-resolved before each activation.
     */
    public Object _config;
    public volatile FiberState state = FiberState.PENDING;
    public Map<String, Impl> store;
    public volatile CompletableFuture<Void> inertia;
    /**
     * TS {@code Fiber.entry} — the loader {@code Entry} owning this fiber.
     */
    public com.openjiuwen.swarm.plugin.cordis.plugin.loader.Entry entry;
    private volatile Throwable _error;

    public Fiber(Context parent, Object config, Map<String, Object> inject,
                 Plugin.Runtime runtime, Supplier<List<String>> getOuterStack) {
        this.parent = parent;
        this.config = config;
        this._config = config;
        this.inject = inject != null ? inject : new LinkedHashMap<>();
        this.runtime = runtime;

        Consumer<Disposable<?>> collect = d -> _disposables.push(d);

        if (runtime != null) {
            this.uid = (long) parent.registry().counter();
            this.ctx = parent.extend(Map.of("fiber", this));

            if (!this.inject.isEmpty()) {
                Map<String, Object> childIntercept = new LinkedHashMap<>(parent.intercept);
                for (var e : this.inject.entrySet()) {
                    if (e.getValue() == null) continue;
                    childIntercept.put(e.getKey(), e.getValue());
                }
                this.ctx.intercept = childIntercept;
            }

            this._runner = new EffectRunner(Symbols.INACTIVE,
                    () -> runtime.invoker().apply(this.ctx, this.config),
                    collect, getOuterStack);

            this.ctx.emit("internal/plugin", this);

            for (String name : this.inject.keySet()) {
                _checkImpl(name);
            }

            // EAGER: call parent.fiber().effect(callback, 'ctx.plugin()') and
            // trigger it immediately via .get() so the plugin's apply runs during
            // construction (TS line 170-199). The effect registers on the parent
            // fiber; its dispose future is stored as this.dispose.
            AsyncDisposable effectDisp = parent.fiber().effect(() -> {
                Runnable remove = runtime.fibers().push(this);
                try {
                    this.config = resolveConfig(runtime, config);
                    _refresh();
                } catch (Throwable error) {
                    this.ctx.logger().error(error);
                    this._error = error;
                }
                // Return the teardown disposable.
                final Runnable removeF = remove;
                return (Disposable<CompletableFuture<Void>>) () -> {
                    CompletableFuture<CompletableFuture<Void>> outer = new CompletableFuture<>();
                    this.uid = null;
                    emitPluginDisposed(this.ctx, this);
                    if (this.ctx.registry().has(runtime.callback())) {
                        removeF.run();
                        if (runtime.fibers().size() == 0) {
                            this.ctx.registry().delete(runtime.callback());
                        }
                    }
                    _setEpoch(Symbols.INACTIVE);
                    CompletableFuture<Void> chain = this.inertia;
                    if (chain == null) {
                        outer.complete(CompletableFuture.completedFuture(null));
                    } else {
                        chain.whenComplete((v, err) -> outer.complete(CompletableFuture.completedFuture(null)));
                    }
                    return outer.thenCompose(Function.identity());
                };
            }, "ctx.plugin()");
            final AsyncDisposable captured = effectDisp;
            this.dispose = () -> captured.get();
        } else {
            // Root fiber.
            this.uid = 0L;
            this.ctx = parent;
            this.state = FiberState.ACTIVE;
            this.store = new LinkedHashMap<>();
            this._runner = new EffectRunner("", () -> null, collect, getOuterStack);
            this.dispose = () -> this.restart().thenApply(v -> null);
        }
    }

    /**
     * TS {@code emitPluginDisposed(context, fiber)} — notify plugin teardown
     * without allowing one observer to break ownership cleanup: observer
     * errors are logged, never propagated.
     */
    private static void emitPluginDisposed(Context context, Fiber fiber) {
        try {
            context.emit("internal/plugin", fiber);
        } catch (Throwable error) {
            context.logger().error(error);
        }
    }

    // ── name ────────────────────────────────────────────────────────────

    private static RuntimeException wrap(Throwable t) {
        if (t instanceof RuntimeException re) return re;
        if (t instanceof Error e) throw e;
        return new RuntimeException(t);
    }

    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while (cur instanceof java.util.concurrent.CompletionException ce && ce.getCause() != null) {
            cur = ce.getCause();
        }
        return cur;
    }

    // ── _execute (dispatch on Effect shape, §3.2.1) ─────────────────────

    private static Object resolveConfig(Plugin.Runtime runtime, Object config) {
        if (runtime == null || runtime.Config() == null) return config;
        ConfigSchema.Result result = runtime.Config().validate(config);
        if (result.issues() != null && !result.issues().isEmpty()) {
            throw new ValidationError(result.issues().stream()
                    .map(i -> new ValidationError.Issue(i.message(), i.path())).toList());
        }
        return result.value();
    }

    public String name() {
        Fiber f = this;
        do {
            if (f.runtime != null && f.runtime.name() != null) return f.runtime.name();
            f = f.parent.fiber();
        } while (f != f.parent.fiber());
        return "root";
    }

    public void assertActive() {
        if (this.uid != null) return;
        throw new CordisError(CordisError.Code.INACTIVE_EFFECT);
    }

    // ── effect() — the public effect-registration API ───────────────────

    @SuppressWarnings("unchecked")
    private CompletableFuture<Void> _execute(EffectRunner runner) {
        Object effect;
        try {
            effect = runner.execute.get();
        } catch (Throwable t) {
            // sync throw → roll back collected, rethrow (§3.2.1 rule 1)
            throw wrap(t);
        }

        if (effect == null) {
            return CompletableFuture.completedFuture(null);
        } else if (effect instanceof Disposable<?> d) {
            runner.collect.accept(d);
            return CompletableFuture.completedFuture(null);
        } else if (effect instanceof CompletableFuture<?> cf) {
            // async return (§3.2.1 rule 2): collect the disposable on resolve; on
            // rejection, swallow + log via ctx.logger.error — the disposal still
            // resolves cleanly (TS: task.catch(() => dispose()).catch(logger.error)).
            CompletableFuture<Disposable<?>> future = (CompletableFuture<Disposable<?>>) cf;
            return future
                    .thenAccept(d -> {
                        if (d != null) runner.collect.accept(d);
                    })
                    .exceptionally(err -> {
                        if (runner.epoch instanceof Boolean b && b) {
                            // auto-dispose collected disposables, then log (never rethrow)
                            runner.disposeAll.get().run();
                        }
                        this.ctx.logger().error(unwrap(err));
                        return null;
                    });
        } else if (effect instanceof Iterable<?> iter) {
            try {
                for (Object d : iter) {
                    if (d instanceof Disposable<?> disp) runner.collect.accept(disp);
                }
                return CompletableFuture.completedFuture(null);
            } catch (Throwable t) {
                throw wrap(t);
            }
        } else if (effect instanceof AsyncIterator<?> it) {
            // TS: when the effect's epoch flips (disposal), the consumer stops
            // pulling, which freezes a pull-based producer. Java producers are
            // push-based and race every step against the iterator's aborted
            // future — so disposal aborts the iterator, which short-circuits
            // any pending producer step (SKILL §4.3.1).
            runner.onEpochFalse = () -> {
                it.close();
                // flip the effect-scoped epoch so the drain loop stops pulling after
                // collecting the in-flight value (TS loop-top epoch check)
                runner.epoch = false;
            };
            return drainAsyncIterator(it, runner);
        } else {
            throw new RuntimeException("Invalid effect");
        }
    }

    private CompletableFuture<Void> drainAsyncIterator(AsyncIterator<?> it, EffectRunner runner) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        drainNextRaw(it, runner, done);
        return done;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void drainNextRaw(AsyncIterator<?> it, EffectRunner runner, CompletableFuture<Void> done) {
        ((AsyncIterator) it).next().handle((result, err) -> {
            if (runner.epoch instanceof Boolean b && !b) {  // TS: if (runner.epoch !== oldEpoch) return
                done.complete(null);
                return null;
            }
            AsyncIterator.Result r = (AsyncIterator.Result) result;
            if (err != null || r == null || r.done()) {
                done.complete(null);
                return null;
            }
            Object value = r.value();
            if (value instanceof Disposable<?> disp) {
                runner.collect.accept(disp);
            }
            // TS loop-top epoch check: after collecting, stop if disposal began or
            // the iterator was closed — the disposables just collected are run by
            // the disposal chain that is waiting on `done`.
            boolean effectStopped = runner.epoch instanceof Boolean b && !b;
            if (effectStopped || it.isClosed()) {
                done.complete(null);
                return null;
            }
            drainNextRaw(it, runner, done);
            return null;
        });
    }

    public AsyncDisposable effect(Supplier<Object> execute, String label) {
        assertActive();

        List<Disposable<?>> disposables = new ArrayList<>();
        final Object lock = new Object();
        Runnable dispose = () -> {
            List<Disposable<?>> toRun;
            synchronized (lock) {
                toRun = new ArrayList<>(disposables);
                Collections.reverse(toRun);
                disposables.clear();
            }
            for (Disposable<?> d : toRun) {
                try {
                    d.get();
                } catch (Throwable t) {
                    this.ctx.logger().error(t);
                }
            }
        };

        EffectRunner runner = new EffectRunner(true, execute::get, d -> {
            synchronized (lock) {
                disposables.add(d);
            }
            _disposables.delete(d);
        }, java.util.List::of);
        runner.disposeAll = () -> dispose;

        CompletableFuture<Void> task;
        try {
            task = _execute(runner);
        } catch (Throwable reason) {
            dispose.run();
            throw wrap(reason);
        }

        task = task != null ? task : CompletableFuture.completedFuture(null);
        final CompletableFuture<Void> taskF = task;
        taskF.exceptionally(err -> {
            dispose.run();
            return null;
        });

        final boolean[] epoch = {true};
        // TS effectInertia: the in-flight disposal future. A second caller
        // (structural owner or outer effect) joins the cleanup already running
        // instead of re-running it.
        final CompletableFuture<Void>[] inFlight = new CompletableFuture[1];
        final String effectLabel = label;
        AsyncDisposable wrapper = new AsyncDisposable() {
            private CompletableFuture<Void> beginDisposal() {
                Runnable stopHook;
                synchronized (epoch) {
                    if (!epoch[0]) {
                        // already disposing: join the in-flight cleanup
                        CompletableFuture<Void> running = inFlight[0];
                        return running != null ? running : taskF.thenRun(dispose);
                    }
                    epoch[0] = false;
                    stopHook = runner.onEpochFalse;
                }
                if (stopHook != null) stopHook.run();
                CompletableFuture<Void> run = taskF.thenRun(dispose);
                synchronized (epoch) {
                    inFlight[0] = run;
                }
                return run;
            }

            @Override
            public CompletableFuture<Void> get() {
                return beginDisposal();
            }

            @Override
            public CompletableFuture<Void> asFuture() {
                return beginDisposal();
            }
        };
        _disposables.push(new LabeledDisposable(effectLabel) {
            @Override
            public CompletableFuture<Void> get() {
                return wrapper.asFuture();
            }
        });
        return wrapper;
    }

    // ── state queries ─────────────────────────────────────────────────

    /**
     * TS {@code getEffects()} — one EffectMeta tree per labeled live effect.
     * Effects are registered with a label; the Java port exposes the labels
     * of the currently-registered disposables.
     */
    public List<String> getEffects() {
        List<String> labels = new ArrayList<>();
        for (Disposable<?> d : _disposables.toList()) {
            if (d instanceof LabeledDisposable ld) labels.add(ld.label());
        }
        return labels;
    }

    /**
     * Collect a {@link Disposable} into this fiber's disposal list so it
     * runs when the fiber disposes. Used by {@link Plugin#of} wrappers
     * that register the plugin's return value as a scoped effect.
     */
    public void collect(Disposable<?> d) {
        if (d != null) _disposables.push(d);
    }

    // ── inject-resolution ─────────────────────────────────────────────

    /**
     * Collect a plain {@link Runnable} disposal callback.
     */
    public void collect(Runnable dispose) {
        if (dispose != null) _disposables.push(new Disposable<>() {
            @Override
            public Object get() {
                dispose.run();
                return null;
            }
        });
    }

    private FiberState getState() {
        if (this.uid == null) return FiberState.DISPOSED;
        if (this._error != null) return FiberState.FAILED;
        if (!Symbols.INACTIVE.equals(this._runner.epoch)) return FiberState.ACTIVE;
        return FiberState.PENDING;
    }

    private void updateState(Supplier<FiberState> callback) {
        FiberState oldState = this.state;
        this.state = callback.get();
        if (this.state == null) this.state = getState();
        if (oldState == this.state) return;
        this.ctx.emit("internal/status", this, oldState);

        if (oldState != FiberState.ACTIVE && this.state != FiberState.ACTIVE) return;
        for (Impl impl : new ArrayList<>(ctx.reflect().store.values())) {
            if (impl.fiber() != this) continue;
            ctx.reflect().notify(List.of(impl.name()), null);
        }
    }

    public void _checkImpl(String name) {
        Impl impl = ctx.reflect().getImpl(name, true, ctx);
        if (impl == null) {
            _storeRemove(name);
            return;
        }
        try {
            if (impl.check() != null && !impl.check().get()) {
                _storeRemove(name);
                return;
            }
        } catch (Throwable error) {
            impl.fiber().ctx.logger().error(error);
            _storeRemove(name);
            return;
        }
        _storePut(name, impl);
    }

    // ── epoch + inertia (§4.4) ────────────────────────────────────────

    private void _storeRemove(String name) {
        if (_runner.storeRef != null) _runner.storeRef.remove(name);
    }

    private void _storePut(String name, Impl impl) {
        if (_runner.storeRef == null) _runner.storeRef = new LinkedHashMap<>();
        _runner.storeRef.put(name, impl);
    }

    public void _refresh() {
        String epoch = "";
        for (String name : this.inject.keySet()) {
            Impl impl = _runner.storeRef == null ? null : _runner.storeRef.get(name);
            if (impl == null) {
                epoch = Symbols.INACTIVE;
                break;
            }
            epoch += ":" + impl.fiber().uid;
        }
        _setEpoch(epoch);
    }

    private void _setEpoch(String epoch) {
        String oldEpoch;
        boolean isReload;
        synchronized (this) {
            oldEpoch = (String) this._runner.epoch;
            if (epoch.equals(oldEpoch)) return;
            this._runner.epoch = epoch;
            if (this.inertia != null) return;
            isReload = !epoch.equals(Symbols.INACTIVE) && Symbols.INACTIVE.equals(oldEpoch);
        }
        // Assign inertia to a deferred future (mirroring TS `async _reload()` /
        // `async _unload()` which return a pending Promise synchronously), then
        // run the body AFTER this assignment so the body's `_updateState`
        // (which may clear inertia) runs strictly after the assignment.
        if (isReload) {
            CompletableFuture<Void> reload = _reloadSetup();
            synchronized (this) {
                this.inertia = reload;
            }
            updateState(() -> FiberState.LOADING);
            _runReloadBody(reload);
        } else {
            CompletableFuture<Void> unload = _unloadSetup();
            synchronized (this) {
                this.inertia = unload;
            }
            updateState(() -> FiberState.UNLOADING);
            _runUnloadBody(unload);
        }
    }

    /**
     * TS {@code async _reload()} setup phase. Returns a deferred future whose
     * body runs only after the caller has assigned {@code this.inertia}.
     * This preserves the TS ordering where the body's {@code _updateState}
     * (which clears {@code this.inertia}) runs strictly after {@code _setEpoch}
     * assigned it.
     */
    private CompletableFuture<Void> _reloadSetup() {
        this.store = _runner.storeRef == null ? new LinkedHashMap<>()
                : new LinkedHashMap<>(_runner.storeRef);
        return new CompletableFuture<>();
    }

    // ── public lifecycle ─────────────────────────────────────────────

    private void _runReloadBody(CompletableFuture<Void> deferred) {
        final String oldEpoch = (String) this._runner.epoch;
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null)
                .thenCompose(unused -> {
                    // TS _reload: this.config = this._resolveConfig(this._config)
                    // before executing the plugin — config resolution may access
                    // injected services, so it re-runs on every activation.
                    this.config = _resolveConfig(this._config);
                    return _execute(this._runner);
                })
                .exceptionally(reason -> {
                    this.ctx.logger().error(unwrap(reason));
                    this._error = unwrap(reason);
                    this._runner.epoch = Symbols.INACTIVE;
                    return null;
                });
        chain.whenComplete((v, err) -> {
            // Determine the next step; assign inertia to a deferred unload
            // future (matching TS's `this.inertia = this._unload()`), then run
            // the body AFTER updateState returns so the body's updateState
            // (which clears inertia and recomputes state) isn't overwritten.
            CompletableFuture<Void> unload = null;
            FiberState next;
            if (this._runner.epoch.equals(oldEpoch)) {
                this.inertia = null;
                next = null;
            } else {
                unload = _unloadSetup();
                synchronized (this) {
                    this.inertia = unload;
                }
                next = FiberState.UNLOADING;
            }
            updateState(() -> next);
            if (unload != null) _runUnloadBody(unload);
            deferred.complete(null);
        });
    }

    private CompletableFuture<Void> _unloadSetup() {
        return new CompletableFuture<>();
    }

    private void _runUnloadBody(CompletableFuture<Void> deferred) {
        List<Disposable<?>> toDispose = _disposables.clear();
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (Disposable<?> dispose : toDispose) {
            CompletableFuture<Void> f = new CompletableFuture<>();
            try {
                Object result = dispose.get();
                if (result instanceof CompletableFuture<?> cf) {
                    cf.handle((v, err) -> {
                        if (err != null) this.ctx.logger().error(unwrap(err));
                        f.complete(null);
                        return null;
                    });
                } else {
                    f.complete(null);
                }
            } catch (Throwable reason) {
                this.ctx.logger().error(reason);
                f.complete(null);
            }
            futures.add(f);
        }
        CompletableFuture<Void> chain = CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
        chain.whenComplete((v, err) -> {
            this.store = null;
            // Determine the next step; assign inertia to a deferred reload
            // future if needed, then run the body AFTER updateState returns.
            CompletableFuture<Void> reload = null;
            FiberState next;
            if (Symbols.INACTIVE.equals(this._runner.epoch)) {
                this.inertia = null;
                next = null;
            } else {
                reload = _reloadSetup();
                synchronized (this) {
                    this.inertia = reload;
                }
                next = FiberState.LOADING;
            }
            updateState(() -> next);
            if (reload != null) _runReloadBody(reload);
            deferred.complete(null);
        });
    }

    public CompletableFuture<Fiber> await() {
        CompletableFuture<Void> inertiaNow = this.inertia;
        if (inertiaNow == null) {
            if (this._error != null) return CompletableFuture.failedFuture(this._error);
            return CompletableFuture.completedFuture(this);
        }
        return inertiaNow.thenCompose(v -> await())
                .exceptionally(t -> {
                    throw new RuntimeException(unwrap(t));
                });
    }

    // ── helpers ───────────────────────────────────────────────────────

    public CompletableFuture<Void> restart() {
        Fiber fiber = this.ctx.fiber();
        fiber.assertActive();
        fiber._setEpoch(Symbols.INACTIVE);
        fiber._refresh();
        return fiber.await().thenApply(v -> null);
    }

    public CompletableFuture<Void> update(Object config, boolean noSave) {
        Fiber fiber = this.ctx.fiber();
        fiber.assertActive();
        fiber._config = config;
        if (fiber.state != FiberState.ACTIVE) {
            // Config resolution may access injected services, so defer it until
            // the fiber can activate (TS update() inactive branch).
            fiber._error = null;
            fiber._setEpoch(Symbols.INACTIVE);
            fiber._refresh();
            return CompletableFuture.completedFuture(null);
        }
        Object resolved = fiber._resolveConfig(config);
        Object result = fiber.ctx.events().waterfall(fiber, "internal/update", resolved, noSave,
                (Listener) args -> {
                    fiber.config = resolved;
                    fiber._error = null;
                    return fiber.restart();
                });
        // TS: the waterfall result is the built-in's return (the restart promise);
        // a hook veto (no next() call) yields undefined → nothing to await.
        if (result instanceof CompletableFuture<?> cf) {
            CompletableFuture<Void> typed = cf.thenApply(v -> null);
            typed.exceptionally(err -> {
                throw new RuntimeException(unwrap(err));
            });
            return typed;
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * TS {@code _resolveConfig(config)} — run the {@code internal/config}
     * waterfall (thisArg = this fiber), then apply the runtime's schema.
     */
    private Object _resolveConfig(Object config) {
        Object resolved = this.ctx.events().waterfall(this, "internal/config", config,
                (Listener) args -> args.length > 0 ? args[0] : null);
        return this.runtime != null ? resolveConfig(this.runtime, resolved) : resolved;
    }

    /**
     * The internal EffectRunner (TS interface EffectRunner<T>).
     */
    static final class EffectRunner {
        final Supplier<Object> execute;
        final Consumer<Disposable<?>> collect;
        final Supplier<List<String>> getOuterStack;
        volatile Object epoch;
        /**
         * Roll back everything collected so far (used by the async error path).
         */
        volatile Supplier<Runnable> disposeAll;
        /**
         * Invoked exactly once when the effect's epoch flips to {@code false}
         * (disposal begins). Async-generator effects use it to abort their
         * producer — the TS pull-model equivalent of the consumer stopping.
         */
        volatile Runnable onEpochFalse;
        Map<String, Impl> storeRef;

        EffectRunner(Object epoch, Supplier<Object> execute,
                     Consumer<Disposable<?>> collect, Supplier<List<String>> getOuterStack) {
            this.epoch = epoch;
            this.execute = execute;
            this.collect = collect;
            this.getOuterStack = getOuterStack;
            this.storeRef = new LinkedHashMap<>();
        }
    }

    /**
     * A disposable carrying its effect label (TS {@code EffectMeta}). Used by
     * {@link #getEffects()} to report live effect labels.
     */
    abstract static class LabeledDisposable implements Disposable<CompletableFuture<Void>> {
        private final String label;

        LabeledDisposable(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }
}

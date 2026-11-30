package com.openjiuwen.swarm.plugin.cordis.plugin.loader;

import com.openjiuwen.swarm.plugin.cordis.core.Context;
import com.openjiuwen.swarm.plugin.cordis.core.Inject;
import com.openjiuwen.swarm.plugin.cordis.core.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * TS {@code index.ts} — {@code class Loader extends EntryTree}.
 *
 * <p>The loader is the root {@link EntryTree} plus a set of builtins
 * (by name) and a reference to the (stubbed) {@link ModuleLoader}. It
 * registers itself as the {@code loader} service and installs hooks
 * for {@code internal/update} and {@code internal/plugin} to keep
 * the config tree in sync with fiber lifecycle.
 *
 * <p><b>Adaptations:</b>
 * <ul>
 *   <li>TS {@code extends EntryTree} + {@code Service.config} marker →
 *       Java {@code extends EntryTree} and registers via
 *       {@code ctx.reflect.provide('loader', ...)} in the
 *       constructor (a manual {@link Service}-like setup, since Java
 *       can't extend both {@link EntryTree} and {@link Service}).</li>
 *   <li>TS {@code process.env.CORDIS_SHARED} → always
 *       {@code { startTime: Date.now() }} (no Node env on the JVM).</li>
 *   <li>TS {@code ModuleLoader.fromInternal()} → {@code null} (no
 *       Node ESM internals; see {@link ModuleLoader}).</li>
 *   <li>TS {@code ctx.on('internal/update', ...)} hooks are registered
 *       to mirror config-write and log behaviour; the
 *       {@code this.entry} / {@code this.parent.fiber?.entry} checks
 *       are preserved.</li>
 *   <li>TS {@code defineProperty(this, Service.tracker, ...)} → a
 *       {@link com.openjiuwen.swarm.plugin.cordis.core.Tracker} is not needed for the loader
 *       in Java (no shadow-proxy machinery); we register a plain
 *       {@code provide} call.</li>
 * </ul>
 */
public class Loader extends EntryTree implements com.openjiuwen.swarm.plugin.cordis.core.Plugin {

    public Map<String, Object> envData;
    public String loaderName = "loader";
    public ModuleLoader internal;
    public Map<String, Object> builtins = new LinkedHashMap<>();
    public Loader.Config config;
    public Loader(Context ctx, Loader.Config config) {
        super(ctx);
        this.config = config != null ? config : new Loader.Config(null);
        this.envData = new LinkedHashMap<>();
        this.envData.put("startTime", System.currentTimeMillis());
        this.internal = ModuleLoader.fromInternal();

        if (this.config.baseUrl() != null) {
            this.ctx.baseUrl = this.config.baseUrl();
        }

        // Register the loader service (TS `ctx.reflect.provide('loader', this, this[Service.check])`).
        this.ctx.reflect().provide("loader", this, this::check, this.ctx);

        // TS `ctx.on('internal/update', ..., { global: true, prepend: true })` —
        // after the update completes, write the resolved config back to the
        // entry's options and persist (vendor index.ts second hook). thisArg is
        // the fiber being updated; skip entries whose parent fiber carries the
        // same entry (child plugins of the entry's tree owner) and noSave calls.
        this.ctx.on("internal/update", args -> {
            Object lastArg = args.length > 0 ? args[args.length - 1] : null;
            if (!(lastArg instanceof com.openjiuwen.swarm.plugin.cordis.core.Listener next)) return null;
            Object config0 = args.length > 0 ? args[0] : null;
            boolean noSave = args.length > 1 && Boolean.TRUE.equals(args[1]);
            if (noSave) return next.apply(new Object[0]);  // TS: if (noSave) return next()
            Object nextResult = next.apply(new Object[0]);
            CompletableFuture<?> nf = nextResult instanceof CompletableFuture<?> cf ? cf
                    : CompletableFuture.completedFuture(null);
            return nf.thenCompose(v -> {
                com.openjiuwen.swarm.plugin.cordis.core.Fiber fiber = com.openjiuwen.swarm.plugin.cordis.core.Invocation.currentThis()
                        instanceof com.openjiuwen.swarm.plugin.cordis.core.Fiber f ? f : null;
                if (fiber == null) return CompletableFuture.completedFuture(null);
                Entry entry = fiber.entry;
                if (entry == null) return CompletableFuture.completedFuture(null);
                Entry parentEntry = fiber.parent.fiber() != null ? fiber.parent.fiber().entry : null;
                if (parentEntry == entry) return CompletableFuture.completedFuture(null);
                entry.options.config = config0;
                entry.parent.tree.write();
                return CompletableFuture.completedFuture(null);
            });
        }, com.openjiuwen.swarm.plugin.cordis.core.EventOptions.globalPrepend());

        // TS `ctx.on('internal/update', function (config, _, next) {
        //   if (!this.entry || this.parent.fiber?.entry === this.entry) return next()
        //   self.showLog(this.entry, 'reload'); return next() }, { global: true })` —
        // log the reload for entry-owned fibers.
        this.ctx.on("internal/update", args -> {
            Object lastArg = args.length > 0 ? args[args.length - 1] : null;
            if (!(lastArg instanceof com.openjiuwen.swarm.plugin.cordis.core.Listener next)) return null;
            com.openjiuwen.swarm.plugin.cordis.core.Fiber fiber = com.openjiuwen.swarm.plugin.cordis.core.Invocation.currentThis()
                    instanceof com.openjiuwen.swarm.plugin.cordis.core.Fiber f ? f : null;
            Entry entry = fiber != null ? fiber.entry : null;
            if (entry != null) {
                Entry parentEntry = fiber.parent.fiber() != null ? fiber.parent.fiber().entry : null;
                if (parentEntry != entry) showLog(entry, "reload");
            }
            return next.apply(new Object[0]);
        }, com.openjiuwen.swarm.plugin.cordis.core.EventOptions.globalOnly());

        // TS `ctx.on('internal/plugin', (fiber) => { ... })` — set
        // `fiber.entry` from the parent context's entry meta key and
        // merge the entry's inject config.
        this.ctx.on("internal/plugin", args -> {
            if (args.length > 0 && args[0] instanceof com.openjiuwen.swarm.plugin.cordis.core.Fiber fiber) {
                if (fiber.entry == null) {
                    Object parentEntry = fiber.parent.meta(Entry.KEY);
                    if (parentEntry instanceof Entry e) {
                        fiber.entry = e;
                        Inject.mergeInto(fiber.inject, e.options.inject);
                    }
                }
            }
            return null;
        });

        // TS `ctx.plugin(isolate)` — the isolate plugin is omitted in Java
        // (see `IsolatePlugin` divergence note).
    }
    public Loader(Context ctx) {
        this(ctx, null);
    }

    /**
     * TS {@code [Service.check]()} — return false if
     * {@code Intercept.await} is set and there are pending tasks.
     */
    public boolean check() {
        Object resolved = resolveInterceptConfig();
        return !(resolved instanceof Intercept i) || i.await() == null || !i.await()
                || getTasks().isEmpty();
    }

    @SuppressWarnings("unchecked")
    private Object resolveInterceptConfig() {
        Map<String, Object> intercept = this.ctx.intercept;
        if (intercept != null && intercept.containsKey("loader")) {
            Object cfg = intercept.get("loader");
            if (cfg instanceof Map<?, ?> m) {
                Boolean await = (Boolean) m.get("await");
                return new Intercept(await);
            }
        }
        return null;
    }

    /**
     * TS {@code write()} — root tree is in-memory; no-op.
     */
    @Override
    public void write() {
    }

    /**
     * TS {@code showLog(entry, type)} — log plugin lifecycle events if
     * the entry's tree has logging enabled and it's not a group.
     */
    public void showLog(Entry entry, String type) {
        if (entry.options.group != null || !entry.parent.tree.enableLogs) return;
        Object logger = this.ctx.root.get("logger", false);
        if (logger instanceof com.openjiuwen.swarm.plugin.cordis.core.LoggerService ls) {
            com.openjiuwen.swarm.plugin.cordis.core.Logger l = (com.openjiuwen.swarm.plugin.cordis.core.Logger) ls.invoke("loader");
            l.info("%s plugin %C", type, entry.options.name);
        }
    }

    /**
     * TS {@code locate(fiber?)} — walk up the fiber chain to find the
     * owning entry's id.
     */
    public String locate(com.openjiuwen.swarm.plugin.cordis.core.Fiber fiber) {
        com.openjiuwen.swarm.plugin.cordis.core.Fiber f = fiber != null ? fiber : this.ctx.fiber();
        while (true) {
            if (f.entry != null) return f.entry.id();
            com.openjiuwen.swarm.plugin.cordis.core.Fiber next = f.parent.fiber();
            if (f == next) return null;
            f = next;
        }
    }

    /**
     * TS {@code exit()} — no-op on the JVM (no Node signal handling).
     */
    public void exit() {
    }

    @Override
    public void apply(Context ctx, Object config) throws Throwable {
        // No-op: the Loader constructor sets up the tree and service.
    }

    /**
     * TS {@code unwrapExports(exports)} — follow {@code .default} and
     * {@code __esModule} markers. On the JVM, most plugins are direct
     * {@link com.openjiuwen.swarm.plugin.cordis.core.Plugin} instances or {@link Class} objects,
     * so this is usually a no-op.
     */
    public Object unwrapExports(Object exports) {
        if (exports == null) return exports;
        // In Java, there's no ESM/CJS interop; return as-is.
        return exports;
    }

    // ── Plugin interface ────────────────────────────────────────────────
    // Loader is both a service and a plugin; when registered via
    // `ctx.plugin(loaderInstance, null)`, the registry calls apply which
    // is a no-op (the constructor already did the setup). The registry
    // then creates a fiber for it.

    /**
     * Convenience to read a config list into the root group and await.
     * Mirrors the {@code MockLoader.read(data)} test helper.
     */
    public CompletableFuture<Void> read(java.util.List<EntryOptions> data) {
        return root.update(data).thenCompose(v -> await());
    }

    /**
     * Convenience to create an entry and return its id.
     * Mirrors {@code MockLoader.create(options, parent?)}.
     */
    public CompletableFuture<String> create(EntryOptions options, String parent) {
        return super.create(options, parent, Integer.MAX_VALUE);
    }

    public CompletableFuture<String> create(EntryOptions options) {
        return super.create(options, null, Integer.MAX_VALUE);
    }

    /**
     * TS {@code Loader.Intercept} — intercept config for the loader service.
     */
    public record Intercept(Boolean await) {
    }

    /**
     * TS {@code Loader.Config}.
     */
    public record Config(String baseUrl) {
    }
}

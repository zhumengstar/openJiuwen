package com.openjiuwen.swarm.plugin.cordis.plugin.loader;

import com.openjiuwen.swarm.plugin.cordis.core.Context;
import com.openjiuwen.swarm.plugin.cordis.core.Fiber;
import com.openjiuwen.swarm.plugin.cordis.core.Symbols;
import com.openjiuwen.swarm.plugin.cordis.utils.DeepEqual;

import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * TS {@code config/entry.ts} — {@code class Entry}.
 *
 * <p>An {@code Entry} represents one plugin instance in the config
 * tree. It owns a child {@link Context}, an optional {@link Fiber}
 * (once the plugin is loaded), and a mutable {@link EntryOptions}.
 *
 * <p><b>Adaptations:</b>
 * <ul>
 *   <li>TS {@code Entry.key = Symbol.for('cordis.entry')} →
 *       {@link Symbols#ENTRY} string key stored in the context meta.</li>
 *   <li>TS {@code ctx.extend({ [Entry.key]: this })} →
 *       {@link Context#extend(Map)} with the entry under the
 *       {@link Symbols#ENTRY} key; a {@code entry()} accessor on
 *       {@link Context} resolves it by walking the parent chain.</li>
 *   <li>TS {@code interpolate(ctx, config)} (JS expression evaluation
 *       via {@code with (ctx) eval(expr)}) is omitted for safety; the
 *       config is returned as-is.</li>
 *   <li>TS {@code getOuterStack} (stack-frame augmentation via
 *       {@code composeError}) is a no-op that returns an empty list.</li>
 *   <li>TS {@code _initTask ??= ...} caching uses a
 *       {@link CompletableFuture} field that is cleared in a
 *       {@code finally} block.</li>
 * </ul>
 */
public class Entry {

    /**
     * TS {@code Entry.key = Symbol.for('cordis.entry')}.
     */
    public static final String KEY = Symbols.ENTRY;
    private final Loader loader;
    public Context ctx;
    public Fiber fiber;
    public EntryGroup parent;
    public EntryOptions options = new EntryOptions();
    public EntryGroup subgroup;
    public EntryTree subtree;
    public CompletableFuture<Void> initTask;

    public Entry(Loader loader) {
        this.loader = loader;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(KEY, this);
        // TS `ctx.extend({ [Entry.key]: this })` — the entry's context is a
        // child of the loader's root context. Its prototype (parent) is
        // re-parented in `patchContext` to the parent group's context.
        this.ctx = loader.ctx.extend(meta);
        this.ctx.emit("loader/entry-init", this);
    }

    @SuppressWarnings("unchecked")
    private static void mergeOptions(EntryOptions target, EntryOptions source) {
        if (source == null) return;
        if (source.id != null) target.id = isNullable(source.id) ? null : source.id;
        if (source.name != null) target.name = isNullable(source.name) ? null : source.name;
        if (source.config != null) target.config = isNullable(source.config) ? null : source.config;
        if (source.group != null) target.group = isNullable(source.group) ? null : source.group;
        if (source.disabled != null) target.disabled = isNullable(source.disabled) ? null : source.disabled;
        if (source.inject != null) target.inject = isNullable(source.inject) ? null : source.inject;
        if (source.intercept != null) target.intercept = isNullable(source.intercept) ? null : source.intercept;
        if (source.isolate != null) target.isolate = isNullable(source.isolate) ? null : source.isolate;
    }

    /**
     * TS {@code isNullable(value)} — {@code true} if {@code value} is
     * {@code null} or {@code undefined}. In Java, {@code null} covers
     * both; this method exists for symmetry and always returns
     * {@code false} (the null check is in the caller).
     */
    private static boolean isNullable(Object value) {
        return false;
    }

    /**
     * TS {@code sortKeys(object)} — reorder option fields with
     * {@code id, name} first, {@code config} last, alphabetically in
     * between. In Java, this is a no-op since {@link EntryOptions} has
     * fixed fields, but we keep it for symmetry.
     */
    private static void sortKeys(EntryOptions options) {
        // No-op: Java fields are fixed-order. The TS version sorts object
        // keys for deterministic serialization; the Java record's fields
        // are already in a stable order.
    }

    private static List<String> diffKeys(EntryOptions a, EntryOptions b) {
        Set<String> keys = new LinkedHashSet<>();
        if (a.id != null) keys.add("id");
        if (a.name != null) keys.add("name");
        if (a.config != null) keys.add("config");
        if (a.group != null) keys.add("group");
        if (a.disabled != null) keys.add("disabled");
        if (a.inject != null) keys.add("inject");
        if (a.intercept != null) keys.add("intercept");
        if (a.isolate != null) keys.add("isolate");
        if (b.id != null) keys.add("id");
        if (b.name != null) keys.add("name");
        if (b.config != null) keys.add("config");
        if (b.group != null) keys.add("group");
        if (b.disabled != null) keys.add("disabled");
        if (b.inject != null) keys.add("inject");
        if (b.intercept != null) keys.add("intercept");
        if (b.isolate != null) keys.add("isolate");
        List<String> diff = new ArrayList<>();
        for (String key : keys) {
            if (!DeepEqual.deepEqual(get(a, key), get(b, key))) diff.add(key);
        }
        return diff;
    }

    private static Object get(EntryOptions o, String key) {
        return switch (key) {
            case "id" -> o.id;
            case "name" -> o.name;
            case "config" -> o.config;
            case "group" -> o.group;
            case "disabled" -> o.disabled;
            case "inject" -> o.inject;
            case "intercept" -> o.intercept;
            case "isolate" -> o.isolate;
            default -> null;
        };
    }

    public Context context() {
        return this.ctx;
    }

    /**
     * TS {@code get id()} — the fully-qualified id, prefixed by the
     * ancestor entry's id (if any) via {@link EntryTree#SEP}.
     */
    public String id() {
        String id = options.id;
        Entry ancestor = parent.tree.ctx.fiber().entry;
        if (ancestor != null) {
            id = ancestor.id() + EntryTree.SEP + id;
        }
        return id;
    }

    /**
     * TS {@code get disabled()} — {@code true} if this entry or any
     * ancestor is disabled (groups are always enabled).
     */
    public boolean disabled() {
        if (Boolean.TRUE.equals(options.group)) return false;
        Entry entry = this;
        while (entry != null) {
            if (Boolean.TRUE.equals(entry.options.disabled)) return true;
            Entry ancestor = entry.parent.ctx.fiber().entry;
            entry = ancestor;
        }
        return false;
    }

    /**
     * TS {@code _resolveConfig(plugin)} — if the plugin is a group,
     * return the options config directly; otherwise interpolate. The
     * Java version skips interpolation (no {@code eval} on JVM).
     */
    public Object resolveConfig(Object plugin) {
        return options.config;
    }

    /**
     * TS {@code async refresh()} — re-init if not disabled and no
     * fiber yet.
     */
    public CompletableFuture<Void> refresh() {
        if (fiber != null) return CompletableFuture.completedFuture(null);
        if (disabled()) return CompletableFuture.completedFuture(null);
        return init();
    }

    /**
     * TS {@code async update(options, create=false, force=false)} —
     * merge or replace options, then either dispose (if disabled),
     * patch the context (if fiber exists), or init.
     */
    public CompletableFuture<String> update(
            EntryOptions newOptions, boolean create, boolean force) {
        EntryOptions legacy = this.options.copy();

        // step 1: update options
        if (create) {
            this.options = newOptions;
        } else {
            mergeOptions(this.options, newOptions);
        }
        sortKeys(this.options);

        // step 2: dispose if disabled
        if (disabled()) {
            if (fiber != null) {
                try {
                    fiber.dispose.get();
                } catch (Throwable error) {
                    this.options = legacy;  // TS: rollback options on dispose failure
                    throw error;
                }
            }
            return CompletableFuture.completedFuture(null);
        }

        // step 3: check changes / patch or init
        if (fiber != null && fiber.uid != null) {
            List<String> diff = diffKeys(this.options, legacy);
            if (diff.isEmpty() && !force) {
                return CompletableFuture.completedFuture(null);
            }
            this.context().emit("loader/partial-dispose", this, legacy, true);
            try {
                patchContext(diff);
            } catch (Throwable error) {
                // TS: rollback — restore previous options and re-patch.
                this.options = legacy;
                try {
                    patchContext(diff);
                } catch (Throwable rollbackError) {
                    throw new RuntimeException("failed to roll back loader entry "
                            + options.id + " (" + options.name + ")", rollbackError);
                }
                throw error;
            }
        } else {
            return init().whenComplete((v, error) -> {
                if (error != null) this.options = legacy;  // TS: rollback options on init failure
            }).thenApply(x -> id());
        }
        return CompletableFuture.completedFuture(id());
    }

    // ── option utilities ───────────────────────────────────────────────

    /**
     * TS {@code getOuterStack} — returns an empty list on the JVM.
     */
    public List<String> getOuterStack() {
        List<String> result = new ArrayList<>();
        Entry entry = this;
        while (entry != null) {
            result.add("    at " + entry.parent.tree.ctx.baseUrl + "#" + entry.options.id);
            Entry ancestor = entry.parent.ctx.fiber().entry;
            entry = ancestor;
        }
        return result;
    }

    /**
     * TS {@code async init()} — cache the init task, clear it on
     * completion, then await the fiber and notify the loader service.
     */
    public CompletableFuture<Void> init() {
        if (initTask != null) return initTask;
        CompletableFuture<Void> doInitFut = doInit();
        // Assign initTask to the doInit future, then clear it in a separate
        // whenComplete chained AFTER the assignment so the clear runs after
        // the field is set (not before, which would be a no-op).
        initTask = doInitFut;
        doInitFut.whenComplete((v, err) -> initTask = null);
        final CompletableFuture<Void> task = doInitFut;
        return task.thenCompose(v -> {
            if (fiber != null) {
                return fiber.await().whenComplete((f, e) -> {
                    if (!loader.getTasks().isEmpty()) return;
                    ctx.reflect().notify(java.util.List.of("loader"), (c, n) -> true);
                }).thenApply(f -> null);
            }
            return CompletableFuture.completedFuture(null);
        });
    }

    /**
     * TS {@code updateError(stage, options, cause)} — wrapped loader failure.
     */
    private RuntimeException updateError(String stage, Throwable cause) {
        String detail = cause.getMessage() != null ? cause.getMessage() : String.valueOf(cause);
        return new RuntimeException("failed to " + stage + " loader entry "
                + options.id + " (" + options.name + "): " + detail, cause);
    }

    private CompletableFuture<Void> doInit() {
        CompletableFuture<Object> importFuture;
        try {
            Object exports = parent.tree.importByName(options.name);
            if (exports == null) {
                return CompletableFuture.failedFuture(updateError("import",
                        new IllegalArgumentException("cannot resolve plugin " + options.name)));
            }
            importFuture = CompletableFuture.completedFuture(exports);
        } catch (Throwable error) {
            // TS: throw updateError('import', this.options, error)
            return CompletableFuture.failedFuture(updateError("import", error));
        }
        return importFuture.thenAccept(exports -> {
            Object plugin = loader.unwrapExports(exports);
            patchContext(new ArrayList<>());
            loader.showLog(this, "apply");
            fiber = ctx.registry().plugin(plugin, resolveConfig(plugin), ctx);
        });
    }

    /**
     * TS {@code _patchContext(diff)} — set the context's prototype to
     * the parent's context, and reload the fiber if config changed.
     *
     * <p><b>Adaptation:</b> {@code ctx.parent} is final in Java (set at
     * construction); the prototype-link is established when the entry's
     * context is created as a child of the loader's root. The waterfall
     * callback runs the fiber reload if config changed.
     */
    private void patchContext(List<String> diff) {
        // TS `this.context.waterfall('loader/patch-context', this, async () => {...})`
        // — the inner listener is the last dispatch arg; hooks call `next` to
        // continue into it. The inner re-fires the fiber update if config changed.
        com.openjiuwen.swarm.plugin.cordis.core.Listener inner = callArgs -> {
            if (fiber != null && fiber.uid != null
                    && (diff.contains("config") || Boolean.TRUE.equals(options.group))) {
                Object cfg = resolveConfig(fiber.runtime.callback());
                return fiber.update(cfg, true);   // TS: await this.fiber.update(...)
            }
            return null;
        };
        ctx.events().waterfall(null, "loader/patch-context", this, inner);
    }
}

package com.openjiuwen.swarm.plugin.cordis.plugin.loader;

import com.openjiuwen.swarm.plugin.cordis.core.Context;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * TS {@code config/tree.ts} — {@code abstract class EntryTree}.
 *
 * <p>An {@code EntryTree} owns the in-memory store of {@link Entry}
 * objects, keyed by id. It provides resolution ({@link #resolve},
 * {@link #resolveGroup}), CRUD ({@link #create}, {@link #remove},
 * {@link #update}), enumeration ({@link #entries}), and an
 * {@link #await()} barrier that drains all init/inertia tasks.
 *
 * <p><b>Adaptations:</b>
 * <ul>
 *   <li>TS uses a JS generator for {@code entries()}; Java returns a
 *       {@link List} (eagerly materialized).</li>
 *   <li>TS {@code import(name)} delegates to Node's ESM loader or
 *       {@code ctx.loader.builtins}; Java only supports the
 *       {@code builtins} path and an overridable
 *       {@link #doImport(String)} hook for subclasses (e.g.
 *       {@code MockLoader}).</li>
 *   <li>TS {@code composeError} (outer-stack augmentation) is omitted;
 *       Java throws a plain exception.</li>
 * </ul>
 */
public abstract class EntryTree {

    public static final String SEP = ":";
    /**
     * TS {@code store: Dict<Entry> = Object.create(null)}.
     */
    public final Map<String, Entry> store = new LinkedHashMap<>();
    public Context ctx;
    public boolean enableLogs;
    public EntryGroup root;

    public EntryTree(Context ctx) {
        // Mirror TS `ctx.extend({ baseUrl: ctx.baseUrl })`.
        this.ctx = ctx.extend(new LinkedHashMap<>());
        this.ctx.baseUrl = ctx.baseUrl;
        this.root = new EntryGroup(this.ctx, this);
        Entry entry = this.ctx.fiber().entry;
        if (entry != null) entry.subtree = this;
    }

    private static Throwable rootCause(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) cur = cur.getCause();
        return cur;
    }

    public Context context() {
        return this.ctx;
    }

    /**
     * TS {@code *entries()} — depth-first walk of all entries in the
     * store, recursing into each entry's subtree.
     */
    public List<Entry> entries() {
        List<Entry> result = new ArrayList<>();
        for (Entry entry : new ArrayList<>(store.values())) {
            result.add(entry);
            if (entry.subtree != null) result.addAll(entry.subtree.entries());
        }
        return result;
    }

    /**
     * TS {@code getTasks()} — collect pending init/inertia futures
     * across all entries. Used by {@link #await()} to drain.
     */
    public List<CompletableFuture<?>> getTasks() {
        List<CompletableFuture<?>> tasks = new ArrayList<>();
        for (Entry entry : entries()) {
            if (entry.initTask != null) tasks.add(entry.initTask);
            else if (entry.fiber != null && entry.fiber.inertia != null) {
                tasks.add(entry.fiber.inertia);
            }
        }
        return tasks;
    }

    /**
     * TS {@code async await()} — drain all pending tasks, re-checking
     * after each batch (new tasks may be enqueued during drain).
     */
    public CompletableFuture<Void> await() {
        CompletableFuture<Void> result = new CompletableFuture<>();
        drainAwait(result);
        return result;
    }

    private void drainAwait(CompletableFuture<Void> result) {
        List<CompletableFuture<?>> tasks = getTasks();
        if (tasks.isEmpty()) {
            // TS: after the task queue drains, await every entry fiber and surface
            // failures: one rejection rethrows, several aggregate into an
            // AggregateError('loader fibers failed').
            List<CompletableFuture<Object>> outcomes = new ArrayList<>();
            for (Entry entry : entries()) {
                if (entry.fiber == null) continue;
                outcomes.add(entry.fiber.await().thenApply(f -> (Object) f));
            }
            CompletableFuture.allOf(outcomes.toArray(new CompletableFuture[0]))
                    .whenComplete((v, err) -> {
                        List<Throwable> failures = new ArrayList<>();
                        for (CompletableFuture<Object> o : outcomes) {
                            if (o.isCompletedExceptionally()) {
                                try {
                                    o.join();
                                } catch (Throwable t) {
                                    failures.add(rootCause(t));
                                }
                            }
                        }
                        if (failures.size() == 1) {
                            result.completeExceptionally(failures.get(0));
                        } else if (failures.size() > 1) {
                            result.completeExceptionally(
                                    new com.openjiuwen.swarm.plugin.cordis.core.AggregateException(failures, "loader fibers failed"));
                        } else {
                            result.complete(null);
                        }
                    });
            return;
        }
        CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0]))
                .whenComplete((v, err) -> drainAwait(result));
    }

    /**
     * TS {@code ensureId(options)} — assign a random hex id if none is
     * set, ensuring uniqueness within the store.
     */
    public String ensureId(EntryOptions options) {
        if (options.id == null) {
            do {
                options.id = Long.toHexString(Double.doubleToLongBits(
                        Math.random() * Long.MAX_VALUE)).substring(0, 8);
            } while (store.containsKey(options.id));
        }
        return options.id;
    }

    /**
     * TS {@code resolve(id)} — walk the {@code a:b:c} path through
     * nested subtrees to find the leaf entry.
     */
    public Entry resolve(String id) {
        String[] parts = id.split(java.util.regex.Pattern.quote(SEP), -1);
        EntryTree tree = this;
        String finalId = parts[parts.length - 1];
        for (int i = 0; i < parts.length - 1; i++) {
            Entry e = tree.store.get(parts[i]);
            tree = e != null ? e.subtree : null;
            if (tree == null) throw new IllegalArgumentException("cannot resolve entry " + id);
        }
        Entry entry = tree.store.get(finalId);
        if (entry == null) throw new IllegalArgumentException("cannot resolve entry " + id);
        return entry;
    }

    /**
     * TS {@code resolveGroup(id)} — resolve an entry's subgroup, or the
     * root group if {@code id} is {@code null}.
     */
    public EntryGroup resolveGroup(String id) {
        if (id == null) return this.root;
        Entry entry = resolve(id);
        if (entry.subgroup == null) {
            throw new IllegalArgumentException("entry " + id + " is not a group");
        }
        return entry.subgroup;
    }

    /**
     * TS {@code async create(options, parent?, position?)} — insert a
     * new entry into a group's data list, persist via {@link #write()},
     * then create the entry.
     */
    public CompletableFuture<String> create(
            EntryOptions options, String parent, int position) {
        EntryGroup group = resolveGroup(parent);
        group.data.add(Math.min(position, group.data.size()), options);
        group.tree.write();
        return group.create(options);
    }

    /**
     * Convenience: {@code create(options, null, Integer.MAX_VALUE)}.
     */
    public CompletableFuture<String> create(EntryOptions options) {
        return create(options, null, Integer.MAX_VALUE);
    }

    /**
     * Convenience: {@code create(options, parent, Integer.MAX_VALUE)}.
     */
    public CompletableFuture<String> create(EntryOptions options, String parent) {
        return create(options, parent, Integer.MAX_VALUE);
    }

    /**
     * TS {@code remove(id)} — unlink and dispose an entry, persist.
     */
    public void remove(String id) {
        Entry entry = resolve(id);
        entry.parent.remove(id);
        entry.parent.tree.write();
    }

    /**
     * TS {@code async update(id, options, parent?, position?)} — move
     * an entry between groups (if {@code parent} is specified) then
     * update its options.
     */
    public CompletableFuture<String> update(
            String id, EntryOptions options, String parent, Integer position) {
        Entry entry = resolve(id);
        EntryGroup source = entry.parent;
        if (parent != null) {
            EntryGroup target = resolveGroup(parent);
            source.unlink(entry.options);
            target.data.add(position != null ? Math.min(position, target.data.size())
                    : target.data.size(), entry.options);
            target.tree.write();
            entry.parent = target;
        }
        source.tree.write();
        return entry.update(options, false, true);
    }

    /**
     * Convenience: {@code update(id, options, null, null)} (no move).
     */
    public CompletableFuture<String> update(String id, EntryOptions options) {
        return update(id, options, null, null);
    }

    /**
     * Convenience: {@code update(id, options, parent, null)}.
     */
    public CompletableFuture<String> update(String id, EntryOptions options, String parent) {
        return update(id, options, parent, null);
    }

    /**
     * TS {@code import(name, getOuterStack?)} — resolve a plugin by
     * name. Builtins ({@code cordis:...}) come from
     * {@code ctx.loader.builtins}; everything else delegates to
     * {@link #doImport(String)}, which subclasses override to provide
     * plugin resolution (e.g. {@code MockLoader} returns a registered
     * mock).
     *
     * <p><b>Divergence:</b> the TS version falls back to Node's
     * {@code import()} via {@code ctx.loader.internal}; the Java version
     * has no such fallback and returns {@code null} by default.
     */
    public Object importByName(String name) {
        Loader loader = ctx.loader();
        if (name.startsWith("cordis:")) {
            return loader != null ? loader.builtins.get(name.substring(7)) : null;
        }
        Object resolved = doImport(name);
        if (resolved == null && loader != null) {
            // JVM fallback for plain specifiers: the loader's builtins registry
            // (the TS path is Node ESM import, unavailable here).
            resolved = loader.builtins.get(name);
        }
        return resolved;
    }

    /**
     * Overridable hook for plugin resolution by name. The default
     * implementation returns {@code null} (no dynamic import on the JVM).
     */
    protected Object doImport(String name) {
        return null;
    }

    /**
     * TS {@code abstract write()} — persist the tree to its backing store.
     */
    public abstract void write();
}

package com.openjiuwen.swarm.plugin.cordis.plugin.loader;

import com.openjiuwen.swarm.plugin.cordis.core.Context;
import com.openjiuwen.swarm.plugin.cordis.core.Symbols;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * TS {@code config/group.ts} — {@code class EntryGroup}.
 *
 * <p>A group owns a {@code data} list of {@link EntryOptions} and
 * manages the CRUD lifecycle of its child entries. The root group of
 * an {@link EntryTree} is created in the tree's constructor; nested
 * groups are created by the {@code Group} service plugin (see
 * {@link Group}).
 *
 * <p><b>Adaptations:</b>
 * <ul>
 *   <li>TS {@code Object.fromEntries(map.map(o => [o.id, o]))} uses
 *       object identity for lookup; Java uses a {@link LinkedHashMap}
 *       keyed by id (or a synthetic anonymous key for id-less
 *       options).</li>
 *   <li>TS {@code Promise.all(ids.map(...))} → Java sequential
 *       {@code CompletableFuture.allOf} with collected futures.</li>
 * </ul>
 */
public class EntryGroup {

    /**
     * TS {@code EntryGroup.key = Symbol.for('cordis.group')}.
     */
    public static final String KEY = Symbols.ENTRY_GROUP_KEY;

    public Context ctx;
    public EntryTree tree;
    public List<EntryOptions> data = new ArrayList<>();

    public EntryGroup(Context ctx, EntryTree tree) {
        this.ctx = ctx;
        this.tree = tree;
        Entry entry = ctx.fiber().entry;
        if (entry != null) entry.subgroup = this;
    }

    private static Throwable rootCause(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) cur = cur.getCause();
        return cur;
    }

    private static RuntimeException asRuntime(Throwable t) {
        return t instanceof RuntimeException re ? re : new RuntimeException(t);
    }

    public Context context() {
        return this.ctx;
    }

    /**
     * TS {@code async create(options)} — ensure an id, find-or-create
     * an {@link Entry} in the store, fix up its parent reference, then
     * {@link Entry#update} with {@code create=true}.
     */
    public CompletableFuture<String> create(EntryOptions options) {
        String id = tree.ensureId(options);
        Entry existing = tree.store.get(id);
        final Entry entry = existing != null ? existing : new Entry(tree.ctx.loader());
        if (existing == null) tree.store.put(id, entry);
        entry.parent = this;
        return entry.update(options, true, true).thenApply(v -> entry.id());
    }

    /**
     * TS {@code unlink(options)} — remove {@code options} from {@code data}.
     */
    public void unlink(EntryOptions options) {
        data.removeIf(o -> o == options);
    }

    /**
     * TS {@code remove(id, isDispose=false)} — dispose the entry's
     * fiber, unlink from data (unless {@code isDispose}), delete from
     * the store, emit {@code loader/partial-dispose}.
     */
    public void remove(String id, boolean isDispose) {
        Entry entry = tree.store.get(id);
        if (entry == null) return;
        if (entry.fiber != null) entry.fiber.dispose.get();
        if (!isDispose) unlink(entry.options);
        tree.store.remove(id);
        entry.context().emit("loader/partial-dispose", entry, entry.options, false);
    }

    /**
     * Convenience: {@code remove(id, false)}.
     */
    public void remove(String id) {
        remove(id, false);
    }

    /**
     * TS {@code async update(config)} — diff the new config list
     * against the old, creating new entries and removing deleted ones.
     */
    public CompletableFuture<Void> update(List<EntryOptions> config) {
        List<EntryOptions> oldConfig = this.data;
        this.data = new ArrayList<>(config);

        Map<String, EntryOptions> oldMap = new LinkedHashMap<>();
        for (EntryOptions o : oldConfig) oldMap.put(o.id, o);
        Map<String, EntryOptions> newMap = new LinkedHashMap<>();
        for (EntryOptions o : config) {
            newMap.put(o.id != null ? o.id : "anonymous#" + System.identityHashCode(o), o);
        }

        // TS: duplicate ids are a TypeError.
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (EntryOptions o : config) {
            String id = tree.ensureId(o);
            if (!seen.add(id)) {
                this.data = oldConfig;
                return CompletableFuture.failedFuture(
                        new RuntimeException("duplicate loader entry id: " + id));
            }
        }

        List<String> ids = new ArrayList<>();
        for (String id : oldMap.keySet()) if (!ids.contains(id)) ids.add(id);
        for (String id : newMap.keySet()) if (!ids.contains(id)) ids.add(id);

        // TS: create all (allSettled), then surface failures; on failure roll back
        // — remove entries that were not in the old config (reversing insertion
        // order) and re-create the old config rows.
        List<CompletableFuture<?>> futures = new ArrayList<>();
        List<String> createdIds = new ArrayList<>();
        for (String id : ids) {
            if (newMap.containsKey(id)) {
                final EntryOptions opts = newMap.get(id);
                createdIds.add(id);
                futures.add(create(opts));
            } else {
                remove(id);
            }
        }
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                .handle((v, err) -> {
                    if (ctx.fiber() != null && ctx.fiber().uid == null) return null;  // TS: owner gone, skip
                    if (err == null) {
                        for (String id : oldMap.keySet()) {
                            if (!newMap.containsKey(id)) remove(id, true);
                        }
                        this.data = new ArrayList<>(config);
                        return null;
                    }
                    // rollback
                    List<Throwable> rollbackErrors = new ArrayList<>();
                    List<String> reverse = new ArrayList<>(createdIds);
                    java.util.Collections.reverse(reverse);
                    for (String id : reverse) {
                        if (oldMap.containsKey(id)) continue;
                        try {
                            remove(id, true);
                        } catch (Throwable t) {
                            rollbackErrors.add(t);
                        }
                    }
                    for (EntryOptions options : oldConfig) {
                        try {
                            create(options).join();
                        } catch (Throwable t) {
                            rollbackErrors.add(t);
                        }
                    }
                    this.data = oldConfig;
                    if (!rollbackErrors.isEmpty()) {
                        rollbackErrors.add(0, rootCause(err));
                        throw new com.openjiuwen.swarm.plugin.cordis.core.AggregateException(rollbackErrors, "loader entry rollback failed");
                    }
                    throw asRuntime(rootCause(err));
                });
    }

    /**
     * TS {@code stop()} — remove every entry in this group.
     */
    public void stop() {
        for (EntryOptions options : new ArrayList<>(data)) {
            remove(options.id, true);
        }
    }
}

package com.openjiuwen.swarm.plugin.cordis.plugin.loader;

import com.openjiuwen.swarm.plugin.cordis.core.Context;
import com.openjiuwen.swarm.plugin.cordis.core.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * TS {@code config/group.ts} — {@code class Group extends EntryGroup}.
 *
 * <p>A {@link Service} plugin that manages a list of child entries.
 * When applied, it creates an {@link EntryGroup} on the current
 * fiber's parent tree and reacts to {@code internal/update} events
 * by re-syncing the group's data list.
 *
 * <p><b>Adaptations:</b>
 * <ul>
 *   <li>TS {@code extends EntryGroup} (inheritance) → Java composition:
 *       {@code Group} extends {@link Service} and holds a reference to
 *       its {@link EntryGroup}. This is because Java can't extend both
 *       {@link EntryGroup} and {@link Service} (the registry's
 *       class-form path checks {@code instanceof Service} to call
 *       {@code initAsync()}).</li>
 *   <li>TS {@code async *[Service.init]()} (async generator) → a
 *       synchronous {@link #initAsync()} that registers the stop
 *       callback as a fiber effect then calls
 *       {@link EntryGroup#update(List)}.</li>
 *   <li>TS {@code yield () => this.stop()} registers the cleanup; Java
 *       collects a {@link Runnable} via {@link Context#fiber()}.</li>
 * </ul>
 */
public class Group extends Service {

    /**
     * TS {@code Group[EntryGroup.key] = true} — marks Group as a group plugin.
     */
    public static final String KEY = EntryGroup.KEY;

    /**
     * TS {@code Group.initial: Omit<EntryOptions, 'id'>[] = []}.
     */
    public static List<EntryOptions> initial = new ArrayList<>();

    private final EntryGroup group;
    private final List<EntryOptions> config;

    /**
     * Construct a Group as a class-form plugin. The
     * {@code (Context, Object)} signature matches the registry's
     * reflective constructor invocation for class plugins.
     */
    @SuppressWarnings("unchecked")
    public Group(Context ctx, Object config) {
        super(ctx, "@cordisjs/plugin-group");
        Entry entry = ctx.fiber().entry;
        if (entry == null || entry.parent == null) {
            throw new IllegalStateException("Group must be created within a loader entry");
        }
        this.group = new EntryGroup(ctx, entry.parent.tree);
        entry.subgroup = this.group;
        List<EntryOptions> cfg = (List<EntryOptions>) config;
        this.config = cfg != null ? cfg : new ArrayList<>();
        // TS `ctx.on('internal/update', config => this.update(config))` —
        // per-fiber hook on the group's own fiber (EventsService routes
        // non-global internal/update listeners to fiber._hooks, and the global
        // chaining hook invokes them with [config, noSave, next] on the fiber
        // whose update fired, thisArg = that fiber).
        ctx.on("internal/update", args -> {
            if (args.length > 0 && args[0] instanceof List) {
                @SuppressWarnings("unchecked")
                List<EntryOptions> list = (List<EntryOptions>) args[0];
                this.group.update(list);
            }
            return null;
        });
    }

    /**
     * The underlying {@link EntryGroup}.
     */
    public EntryGroup group() {
        return group;
    }

    /**
     * TS {@code async *[Service.init]()} — register the stop callback
     * as a scoped effect, then sync the group's data list.
     */
    @Override
    protected CompletableFuture<com.openjiuwen.swarm.plugin.cordis.core.Disposable<?>> initAsync() {
        this.ctx.fiber().collect(group::stop);
        return group.update(this.config).thenApply(v -> null);
    }
}

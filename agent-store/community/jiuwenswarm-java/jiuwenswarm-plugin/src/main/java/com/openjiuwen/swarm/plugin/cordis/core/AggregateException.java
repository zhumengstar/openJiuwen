package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.ArrayList;
import java.util.List;

/**
 * TS {@code AggregateError} — thrown by {@link EventsService#parallel} when
 * any listener rejects. {@code events.spec.ts} asserts the aggregate carries
 * <em>both</em> reasons even when one settles synchronously and another
 * later, so we collect them all before throwing.
 */
public class AggregateException extends RuntimeException {

    private final List<Throwable> members;

    public AggregateException(List<Throwable> members) {
        super("aggregate error: " + members.size() + " failures");
        this.members = new ArrayList<>(members);
        for (Throwable t : members) {
            if (t != null) addSuppressed(t);
        }
    }

    /**
     * TS {@code new AggregateError(errors, message)}.
     */
    public AggregateException(List<Throwable> members, String message) {
        super(message);
        this.members = new ArrayList<>(members);
        for (Throwable t : members) {
            if (t != null) addSuppressed(t);
        }
    }

    public List<Throwable> members() {
        return members;
    }
}

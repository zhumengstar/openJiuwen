/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.schema;

import java.util.Objects;

/**
 * Minimal hook-event base mirroring {@code openjiuwen 0.1.9 EventBase}.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.schema.event_base}. Python uses {@code __init_subclass__} to auto-prefix
 * string class attributes whose value contains {@code ":"} with the subclass's {@code scope}; Java has no such
 * metaclass mechanism, so the scope must be supplied explicitly. The static helpers {@link #buildEventName} and
 * {@link #parseEventName} preserve the exact wire format ({@code "scope:event_name"}).
 *
 * @since 0.2.0
 */
public abstract class HookEventBase {

    /** Framework-default scope used when an event name carries no explicit scope. */
    public static final String DEFAULT_SCOPE = "_framework";

    /** Scope of this event class. Subclasses override to their own scope. */
    protected String scope = DEFAULT_SCOPE;

    /**
     * Construct an event base with the framework-default scope.
     *
     * @since 0.2.0
     */
    protected HookEventBase() {
    }

    /**
     * Construct an event base with the given scope.
     *
     * @param scope scope (non-null)
     * @since 0.2.0
     */
    protected HookEventBase(String scope) {
        this.scope = Objects.requireNonNullElse(scope, DEFAULT_SCOPE);
    }

    /**
     * @return this event class's scope
     * @since 0.2.0
     */
    public String getScope() {
        return scope;
    }

    /**
     * Build a scoped event name {@code "scope:event_name"}.
     *
     * @param scope scope
     * @param eventName event name
     * @return {@code "scope:event_name"}
     * @since 0.2.0
     */
    public static String buildEventName(String scope, String eventName) {
        return scope + ":" + eventName;
    }

    /**
     * Parse a scoped event name back into {@code (scope, event_name)}.
     *
     * <p>If the string contains no {@code ":"}, the scope is {@link #DEFAULT_SCOPE} and the whole string is the event
     * name.
     *
     * @param scopedEvent scoped event string
     * @return a two-element array {@code [scope, eventName]}
     * @since 0.2.0
     */
    public static String[] parseEventName(String scopedEvent) {
        int idx = scopedEvent.indexOf(':');
        if (idx >= 0) {
            return new String[] {scopedEvent.substring(0, idx), scopedEvent.substring(idx + 1)};
        }
        return new String[] {DEFAULT_SCOPE, scopedEvent};
    }

    /**
     * Build an event name using this class's scope.
     *
     * @param eventName event name
     * @return {@code "scope:eventName"}
     * @since 0.2.0
     */
    public String getEvent(String eventName) {
        return buildEventName(scope, eventName);
    }
}

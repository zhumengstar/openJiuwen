package com.openjiuwen.swarm.plugin.cordis.core;

/**
 * The shadow/caller redesign (SKILL §3.7). TS uses Proxy traps to inject
 * {@code caller}/{@code shadow} transparently on every service access.
 * Java has no per-call interception on concrete classes, so this is carried
 * via a {@link ThreadLocal} set at dispatch boundaries and read by services
 * that opt in.
 *
 * <ul>
 *   <li>{@code caller} — the consumer Context (the one that called
 *       {@code ctx.inject(['outer'], ...)}).</li>
 *   <li>{@code shadow} — the service's own origin Context, or null if
 *       {@code noShadow} (the assertion-2 case).</li>
 * </ul>
 */
public record Invocation(Context caller, Context shadow) {

    private static final ThreadLocal<Invocation> CURRENT = new ThreadLocal<>();

    private static final ThreadLocal<Object> CURRENT_THIS = new ThreadLocal<>();

    /**
     * The dispatch thisArg visible to the running listener (may be null).
     */
    public static Object currentThis() {
        return CURRENT_THIS.get();
    }

    /**
     * Run a body with the dispatch thisArg visible (used with currentThis()).
     */
    public static <T> T runWithThis(Object thisArg, java.util.function.Supplier<T> body) {
        Object prev = CURRENT_THIS.get();
        try {
            if (thisArg == null) CURRENT_THIS.remove();
            else CURRENT_THIS.set(thisArg);
            return body.get();
        } finally {
            if (prev == null) CURRENT_THIS.remove();
            else CURRENT_THIS.set(prev);
        }
    }

    public static Invocation current() {
        return CURRENT.get();
    }

    public static Context currentCaller() {
        Invocation inv = CURRENT.get();
        return inv == null ? null : inv.caller;
    }

    public static Context currentShadow() {
        Invocation inv = CURRENT.get();
        return inv == null ? null : inv.shadow;
    }

    public static void run(Invocation inv, Runnable body) {
        Invocation prev = CURRENT.get();
        try {
            if (inv == null) CURRENT.remove();
            else CURRENT.set(inv);
            body.run();
        } finally {
            if (prev == null) CURRENT.remove();
            else CURRENT.set(prev);
        }
    }

    /**
     * Set the current invocation directly (pair with {@link #restore}).
     */
    public static void set(Invocation inv) {
        if (inv == null) CURRENT.remove();
        else CURRENT.set(inv);
    }

    /**
     * Restore a previously captured invocation (may be null).
     */
    public static void restore(Invocation prev) {
        if (prev == null) CURRENT.remove();
        else CURRENT.set(prev);
    }
}

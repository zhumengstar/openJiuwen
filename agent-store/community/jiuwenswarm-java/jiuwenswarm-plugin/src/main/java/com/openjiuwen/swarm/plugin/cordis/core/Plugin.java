package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * TS {@code type Plugin = Plugin.Function | Plugin.Constructor | Plugin.Object}.
 * The three shapes collapse in Java (SKILL §3.5):
 * <ul>
 *   <li>an instance of {@link Plugin} (the object-with-apply form) —
 *       implement {@link #apply(Context, Object)};</li>
 *   <li>a {@link Class} that is {@link Plugin}-assignable or a {@link Service}
 *       subclass — instantiated via
 *       {@code Class.getDeclaredConstructor(Context, Object).newInstance()}.</li>
 * </ul>
 *
 * <p>TS decorators / static fields map to instance fields / methods on the
 * Java plugin: {@code name}, {@code inject} (a {@link Map} of name→config,
 * or null), {@code provide}, {@code Config}.
 */
public interface Plugin {

    /**
     * Wrap a TS {@code Plugin.Function} (a function taking {@code ctx})
     * as a {@link Plugin}. The function's return value (a disposable or
     * cleanup callback) is registered as a fiber effect so it runs on
     * dispose.
     */
    static Plugin of(Function<Context, Object> fn) {
        return new FunctionPlugin(fn);
    }

    /**
     * Wrap a {@link Consumer<Context>} (no return value) as a {@link Plugin}.
     */
    static Plugin of(Consumer<Context> fn) {
        return new FunctionPlugin(ctx -> {
            fn.accept(ctx);
            return null;
        });
    }

    /**
     * Wrap a {@link Class} as a {@link Plugin}. The class must have a
     * {@code (Context, Object)} constructor; the registry instantiates
     * it reflectively. This is the TS {@code Plugin.Constructor} shape.
     */
    static Plugin ofClass(Class<?> cls) {
        return new ClassPlugin(cls);
    }

    void apply(Context ctx, Object config) throws Throwable;

    /**
     * TS function plugins return the effect (a promise, disposer, or iterable)
     * that the fiber collects and awaits. Java {@link #apply} is void, so a
     * plugin may instead override this to return the effect value; the
     * registry's invoker awaits/collects whatever it returns. Default: run
     * {@link #apply} and return {@code null}.
     */
    default Object applyEffect(Context ctx, Object config) throws Throwable {
        apply(ctx, config);
        return null;
    }

    default String name() {
        return null;
    }

    default Map<String, Object> inject() {
        return null;
    }

    default String[] provide() {
        return new String[0];
    }

    default ConfigSchema configSchema() {
        return null;
    }

    /**
     * TS {@code Plugin.Runtime} — a registry entry per plugin callback.
     *
     * <p>{@code callback} is the same key that {@code resolve(plugin)} returned
     * (the original {@link Plugin} instance or {@link Class}), used as the
     * registry map key. {@code invoker} is the {@link BiFunction} that actually
     * runs the plugin's apply (calling {@link Plugin#apply} or constructing the
     * class), distinct from the callback identity.
     */
    record Runtime(
            String name,
            DisposableList<Fiber> fibers,
            Object callback,
            BiFunction<Context, Object, Object> invoker,
            ConfigSchema Config
    ) {
    }
}

/**
 * A {@link Plugin} backed by a {@link Function<Context, Object>}.
 */
final class FunctionPlugin implements Plugin {
    private final Function<Context, Object> fn;

    FunctionPlugin(Function<Context, Object> fn) {
        this.fn = fn;
    }

    @Override
    public void apply(Context ctx, Object config) throws Throwable {
        Object ret = fn.apply(ctx);
        if (ret instanceof AsyncDisposable d) ctx.fiber().collect(d);
        else if (ret instanceof Disposable<?> d) ctx.fiber().collect(d);
        else if (ret instanceof Runnable r) ctx.fiber().collect(r);
        else if (ret instanceof Consumer<?>) {
            @SuppressWarnings("unchecked")
            Consumer<Context> c = (Consumer<Context>) ret;
            ctx.fiber().collect(() -> c.accept(ctx));
        }
    }
}

/**
 * A {@link Plugin} backed by a {@link Class} (TS constructor plugin).
 */
record ClassPlugin(Class<?> cls) implements Plugin {

  @Override
  public void apply(Context ctx, Object config) throws Throwable {
    // The registry's makeInvoker handles reflective instantiation;
    // this apply is a fallback that delegates to the same path.
    throw new UnsupportedOperationException(
            "ClassPlugin.apply should not be called directly; use the registry path");
  }
}

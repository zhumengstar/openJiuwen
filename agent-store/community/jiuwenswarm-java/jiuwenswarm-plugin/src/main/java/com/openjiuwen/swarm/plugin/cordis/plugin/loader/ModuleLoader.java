package com.openjiuwen.swarm.plugin.cordis.plugin.loader;

import java.util.concurrent.CompletableFuture;

/**
 * TS {@code internal.ts} — {@code ModuleLoader} abstraction over Node's
 * internal ESM module loader ({@code internal/modules/esm/loader},
 * {@code ModuleJob}, {@code ModuleLoaderV1/V2}, {@code --expose-internals}).
 *
 * <p><b>Divergence (§1 of skill):</b> Node's ESM internals have no JVM
 * analogue. This class is an explicit stub. On the JVM, plugin loading
 * is handled by the {@link Loader}'s {@code builtins} map and by
 * test-side {@code modules} maps (see {@code MockLoader}); there is no
 * dynamic {@code import(specifier)} to delegate to.
 *
 * <p>The TS {@code ModuleLoader.fromInternal()} returns a handle to
 * Node's internal cascaded loader if available; the Java version
 * always returns {@code null}. Callers that check
 * {@code loader.internal != null} will simply take the fallback path
 * (registry lookup), which is the intended Java strategy.
 */
public abstract class ModuleLoader {

    /**
     * TS {@code ModuleLoader.fromInternal()} — always returns
     * {@code null} on the JVM (no Node ESM internals available).
     */
    public static ModuleLoader fromInternal() {
        return null;
    }

    /**
     * TS {@code ModuleLoader#import(specifier, parentURL, importAttributes)}.
     * On the JVM this is a no-op stub; the {@link Loader#import(String)}
     * override in {@code MockLoader} handles test plugin resolution.
     */
    public CompletableFuture<Object> importModule(
            String specifier, String parentURL, Object importAttributes) {
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException(
                        "ModuleLoader.import is not supported on the JVM; "
                                + "use Loader.builtins or a MockLoader instead."));
    }
}

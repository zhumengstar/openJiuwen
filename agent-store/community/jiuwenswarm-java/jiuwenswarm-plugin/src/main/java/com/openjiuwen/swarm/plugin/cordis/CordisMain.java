package com.openjiuwen.swarm.plugin.cordis;

import com.openjiuwen.swarm.plugin.cordis.core.Context;
import com.openjiuwen.swarm.plugin.cordis.plugin.include.Include;
import com.openjiuwen.swarm.plugin.cordis.plugin.loader.Loader;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Java port of the vendor {@code bin.js} CLI entry:
 *
 * <pre>
 * const ctx = new Context()
 * ctx.baseUrl = pathToFileURL(process.cwd()).href + '/'
 * await ctx.plugin(Loader)
 * await ctx.loader.create({ name: '@deepseek-ai/cordis-plugin-include',
 *                           config: { path: './cordis.yml' } })
 * </pre>
 *
 * <p>Bootstraps a root context, installs the {@link Loader} with the current
 * working directory as base URL, and creates an {@link Include} entry that
 * loads {@code cordis.yml}.
 *
 * <p><b>Divergence:</b> the TS entry imports plugin modules via Node's ESM
 * loader ({@code @deepseek-ai/cordis-plugin-include} resolves through
 * {@code node_modules}); on the JVM the {@code Include} class is registered
 * as a {@link Loader#builtins builtin} instead.
 */
public final class CordisMain {

    private CordisMain() {
    }

    public static void main(String[] args) throws Exception {
        Context ctx = new Context();
        String cwd = Paths.get("").toAbsolutePath().toString();
        ctx.baseUrl = Path.of(cwd).toUri().toString();

        Loader loader = new Loader(ctx, new Loader.Config(ctx.baseUrl));
        ctx.plugin(loader, null).await();

        // bin.js: ctx.loader.create({ name: '@deepseek-ai/cordis-plugin-include',
        //                             config: { path: './cordis.yml' } })
        // Register the Include plugin as a builtin (no Node ESM import on the JVM),
        // then create a loader entry that mounts the cordis.yml config file.
        loader.builtins.put("cordis-plugin-include", Include.class);
        com.openjiuwen.swarm.plugin.cordis.plugin.loader.EntryOptions entry = new com.openjiuwen.swarm.plugin.cordis.plugin.loader.EntryOptions(null, "cordis:cordis-plugin-include");
        java.util.Map<String, Object> entryConfig = new java.util.LinkedHashMap<>();
        entryConfig.put("path", "./cordis.yml");
        entry.config = entryConfig;
        loader.create(entry).thenApply(id -> null).join();

        // Keep the process alive: the TS bin exits when the event loop drains;
        // a JVM main would exit immediately, so wait on the loader's quiescence
        // and then park until interrupted (Ctrl-C), like a running cordis app.
        loader.await().join();
        Thread.currentThread().join();
    }
}

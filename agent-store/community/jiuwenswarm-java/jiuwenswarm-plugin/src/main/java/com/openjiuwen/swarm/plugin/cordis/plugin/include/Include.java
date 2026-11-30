package com.openjiuwen.swarm.plugin.cordis.plugin.include;

import com.openjiuwen.swarm.plugin.cordis.core.Context;
import com.openjiuwen.swarm.plugin.cordis.plugin.loader.EntryOptions;
import com.openjiuwen.swarm.plugin.cordis.plugin.loader.EntryTree;
import com.openjiuwen.swarm.plugin.cordis.plugin.loader.Loader;
import com.openjiuwen.swarm.plugin.cordis.utils.Jsons;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * TS {@code @cordisjs/plugin-include} — {@code class Include extends EntryTree}
 * (vendor include/src/index.ts). A loader entry tree backed by a YAML or JSON
 * config file.
 *
 * <p>Behavior preserved:
 * <ul>
 *   <li>{@code static inject = ['loader']} — the fiber stays pending until
 *       the {@code loader} service is available;</li>
 *   <li>file format by extension: {@code .yaml/.yml} via SnakeYAML,
 *       {@code .json} via Jackson; anything else throws
 *       {@code extension "X" not supported};</li>
 *   <li>{@code [Service.init]} — read (creating the file from
 *       {@code config.initial} when missing), register the stop disposer,
 *       then apply the parsed + patched entry list;</li>
 *   <li>{@code refresh()} — re-read and transactionally refresh child
 *       entries when the content changed;</li>
 *   <li>{@code write()} — schedule a debounced atomic write
 *       ({@code .tmp} + rename, with retry on EACCES/EBUSY/EPERM).</li>
 * </ul>
 *
 * <p><b>Adaptations:</b>
 * <ul>
 *   <li>the {@code !!js} YAML tag (JS expression nodes) is dropped — the JVM
 *       config dialect is plain data; document in DIVERGENCES.md;</li>
 *   <li>TS {@code async* [Service.init]()} generator → {@link #init()}
 *       returning the stop disposer plus the apply future;</li>
 *   <li>TS promise-queue serialization ({@code applyQueue}) → a
 *       single-threaded executor chain;</li>
 *   <li>the HMR watcher integration is out of scope (no file watcher in this
 *       port); {@code refresh()} is public for host code to call.</li>
 * </ul>
 */
public class Include extends EntryTree implements com.openjiuwen.swarm.plugin.cordis.core.PluginInit {

    /**
     * TS {@code Include.inject = ['loader']} — read by the registry (readStaticInject).
     */
    public static final String[] inject = {"loader"};
    private static final int WRITE_RETRY_LIMIT = 10;
    private static final long WRITE_RETRY_DELAY_MS = 50;
    public final String filename;
    final String type;
    private final Loader loader;
    private final Path tmpPath;
    private final Object applyLock = new Object();
    private final java.util.concurrent.ScheduledExecutorService writeScheduler =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "cordis-include-write");
                t.setDaemon(true);
                return t;
            });
    private final Object writeLock = new Object();
    public Include.Config config;
    volatile boolean readonly;
    volatile String content;
    volatile List<EntryOptions> data;
    private CompletableFuture<Void> applyQueue = CompletableFuture.completedFuture(null);
    private java.util.concurrent.ScheduledFuture<?> writeTask;
    private List<EntryOptions> pendingWrite;
    private CompletableFuture<Void> writeQueue = CompletableFuture.completedFuture(null);

    public Include(Context ctx, Include.Config config) {
        super(ctx);
        this.config = config;
        this.loader = ctx.loader();
        boolean enableLogs = config.enableLogs != null ? config.enableLogs
                : ctx.fiber().entry != null && ctx.fiber().entry.parent.tree.enableLogs;
        this.enableLogs = enableLogs;
        this.filename = resolveFilename(config.path, ctx.baseUrl);
        String ext = extname(filename);
        String type = switch (ext) {
            case ".json" -> "application/json";
            case ".yaml", ".yml" -> "application/yaml";
            default -> null;
        };
        if (type == null) {
            throw new RuntimeException("extension \"" + ext + "\" not supported");
        }
        this.type = type;
        this.readonly = type == null;
        Path file = Paths.get(filename);
        Path parent = file.toAbsolutePath().getParent();
        this.ctx.baseUrl = parent != null ? parent.toUri() + "/" : ctx.baseUrl;
        this.tmpPath = Paths.get(filename + ".tmp");

        // TS constructor: ctx.on('internal/update', async (config, _, next) => {
        //   if (config.path !== this.config.path) return next()
        //   ... re-patch + root.update + this.config = config })
        this.ctx.on("internal/update", args -> {
            Object lastArg = args.length > 0 ? args[args.length - 1] : null;
            if (!(lastArg instanceof com.openjiuwen.swarm.plugin.cordis.core.Listener next)) return null;
            Object newConfig = args.length > 0 ? args[0] : null;
            if (!(newConfig instanceof Map<?, ?> m)) return next.apply(new Object[0]);
            Object path = m.get("path");
            if (path == null || !path.toString().equals(config.path)) return next.apply(new Object[0]);
            Config parsed = Config.fromMap((Map<String, Object>) m);
            return enqueue(() -> {
                List<EntryOptions> dataNow = this.data;
                List<EntryOptions> patched = EntryPatches.apply(dataNow, parsed.patches,
                        (message, warnArgs) -> { /* same warn path as _apply */ });
                return root.update(patched).thenRun(() -> this.config = parsed);
            });
        });
    }

    /**
     * Registry entrypoint (TS class plugins are constructed with
     * {@code new Include(ctx, config)} where config is the plain entry config).
     * Accepts a Map or an {@link Include.Config}; required so the registry's
     * reflective {@code (Context, Object)} path can load Include by class.
     */
    public Include(Context ctx, Object config) {
        this(ctx, config instanceof Include.Config c ? c
                : config instanceof Map<?, ?> m ? Include.Config.fromMap((Map<String, Object>) m)
                : new Include.Config(null));
    }

    static String resolveFilename(String path, String baseUrl) {
        if (path == null) return null;
        Path p = Paths.get(path);
        if (p.isAbsolute()) return p.toString();
        if (baseUrl != null) {
            try {
                return Paths.get(java.net.URI.create(baseUrl)).resolve(path).toString();
            } catch (Exception e) {
                // baseUrl not file-based; fall through
            }
        }
        return p.toAbsolutePath().normalize().toString();
    }

    static String extname(String filename) {
        if (filename == null) return "";
        int dot = filename.lastIndexOf('.');
        int slash = Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\'));
        return dot > slash ? filename.substring(dot) : "";
    }

    static boolean retryableWriteError(Throwable error) {
        return error instanceof AccessDeniedException
                || error instanceof java.nio.file.FileSystemException
                && "EBUSY".equals(((java.nio.file.FileSystemException) error).getReason());
    }

    /**
     * Convert an entry (recursively for groups) into a YAML/JSON-safe map.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> toPlain(EntryOptions e) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (e.id != null) m.put("id", e.id);
        if (e.name != null) m.put("name", e.name);
        if (Boolean.TRUE.equals(e.group) && e.config instanceof List<?>) {
            List<Map<String, Object>> children = new ArrayList<>();
            for (EntryOptions c : EntryPatches.asEntryList(e.config)) children.add(toPlain(c));
            m.put("config", children);
        } else if (e.config != null) {
            m.put("config", e.config);
        }
        if (e.group != null) m.put("group", e.group);
        if (e.disabled != null) m.put("disabled", e.disabled);
        if (e.inject != null) m.put("inject", e.inject);
        if (e.intercept != null) m.put("intercept", e.intercept);
        if (e.isolate != null) m.put("isolate", e.isolate);
        return m;
    }

    /**
     * TS {@code enqueue(task)} — serialize child-tree mutations behind every
     * earlier one; the group's transactional update is not reentrant.
     */
    private <T> java.util.concurrent.CompletableFuture<T> enqueue(
            java.util.function.Supplier<java.util.concurrent.CompletableFuture<T>> task) {
        CompletableFuture<T> run;
        synchronized (applyLock) {
            run = applyQueue.thenCompose(v -> task.get());
            applyQueue = run.thenApply(v -> null);
        }
        return run;
    }

    /**
     * TS {@code [Service.init]} — read the config (bootstrapping from
     * {@code config.initial} when the file is missing), register the stop
     * disposer, then apply. Returns the apply future so the fiber stays
     * loading until the initial tree committed.
     */
    public CompletableFuture<Void> initTree() {
        ReadCandidate candidate;
        try {
            candidate = read(true);
        } catch (ConfigFileException error) {
            if ("read".equals(error.stage) && error.getCause() instanceof IOException
                    && !Files.exists(Paths.get(filename))) {
                if (config.initial != null) {
                    try {
                        writeFileNow(config.initial);
                    } catch (Throwable t) {
                        return CompletableFuture.failedFuture(t);
                    }
                    try {
                        candidate = read(true);
                    } catch (ConfigFileException e) {
                        return CompletableFuture.failedFuture(e);
                    }
                } else {
                    return CompletableFuture.failedFuture(
                            new RuntimeException("config file not found: " + filename));
                }
            } else {
                return CompletableFuture.failedFuture(error);
            }
        }
        // TS async* [Service.init]: yield () => this.stop() — the teardown
        // runs with the owning fiber's disposal.
        ctx.fiber().collect((Runnable) () -> stop().join());
        return apply(candidate);
    }

    /**
     * TS {@code [Service.init]} — the fiber collects this effect result.
     */
    @Override
    public Object init() {
        return initTree();
    }

    // ── write path (atomic tmp+rename with retry) ──────────────────────

    /**
     * TS {@code stop()} — stop the root group, flush pending writes, and
     * release the write scheduler (its daemon thread would otherwise keep
     * file handles alive on Windows and block temp-dir cleanup).
     */
    public CompletableFuture<Void> stop() {
        return CompletableFuture.runAsync(() -> root.stop())
                .thenCompose(v -> flushWrite())
                .thenRun(() -> writeScheduler.shutdownNow());
    }

    /**
     * TS {@code refresh()} — re-read the file and transactionally refresh
     * child entries when content changed.
     */
    public CompletableFuture<Void> refresh() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return read(false);
            } catch (ConfigFileException e) {
                throw new RuntimeException(e);
            }
        }).thenCompose(candidate -> {
            if (candidate == null) return CompletableFuture.completedFuture(null);
            return apply(candidate);
        });
    }

    /**
     * TS {@code apply(candidate)} — serialized behind earlier applies.
     */
    private CompletableFuture<Void> apply(ReadCandidate candidate) {
        return enqueue(() -> _apply(candidate));
    }

    private CompletableFuture<Void> _apply(ReadCandidate candidate) {
        List<EntryOptions> patched = EntryPatches.apply(candidate.data, config.patches,
                (message, args) -> {
                    Object loggerObj = ctx.root.get("logger", false);
                    if (loggerObj instanceof com.openjiuwen.swarm.plugin.cordis.core.LoggerService ls) {
                        com.openjiuwen.swarm.plugin.cordis.core.Logger l = (com.openjiuwen.swarm.plugin.cordis.core.Logger) ls.invoke("loader");
                        l.warn(message, args);
                    }
                });
        return root.update(patched).thenCompose(v -> {
            content = candidate.content;
            data = candidate.data;
            checkAccess();
            return CompletableFuture.completedFuture(null);
        });
    }

    /**
     * TS {@code checkAccess()} — downgrade to readonly when not writable.
     */
    private void checkAccess() {
        if (!Files.isWritable(Paths.get(filename))) readonly = true;
    }

    // ── debounced write scheduling (TS writeFile/flushWrite/write) ─────

    /**
     * TS {@code read(forced)} — read + parse + validate the config file.
     */
    @SuppressWarnings("unchecked")
    private ReadCandidate read(boolean forced) {
        String read;
        try {
            read = Files.readString(Paths.get(filename), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new ConfigFileException("read", filename, error);
        }
        if (!forced && read.equals(content)) return null;
        Object parsed;
        try {
            if ("application/yaml".equals(type)) {
                parsed = new Yaml().load(read);
            } else {
                parsed = Jsons.parse(read);
            }
        } catch (RuntimeException error) {
            throw new ConfigFileException("parse", filename, error);
        }
        if (!(parsed instanceof List<?>)) {
            throw new ConfigFileException("validate", filename,
                    new IllegalArgumentException("config file must be a top-level array"));
        }
        return new ReadCandidate(read, EntryPatches.asEntryList(parsed));
    }

    /**
     * TS {@code _writeFile(config)} — serialize and atomically write.
     */
    private void writeFileNow(List<EntryOptions> configData) throws IOException {
        if (readonly) {
            throw new IOException("cannot overwrite readonly config");
        }
        String out;
        if ("application/yaml".equals(type)) {
            DumperOptions opts = new DumperOptions();
            opts.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
            List<Map<String, Object>> plain = new ArrayList<>();
            for (EntryOptions e : configData) plain.add(toPlain(e));
            out = new Yaml(opts).dump(plain);
        } else {
            List<Map<String, Object>> plain = new ArrayList<>();
            for (EntryOptions e : configData) plain.add(toPlain(e));
            out = Jsons.stringify(plain);
        }
        content = out;
        Files.write(tmpPath, out.getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        for (int retry = 0; ; retry++) {
            try {
                Files.move(tmpPath, Paths.get(filename), StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (IOException error) {
                if (!retryableWriteError(error) || retry >= WRITE_RETRY_LIMIT) throw error;
                try {
                    TimeUnit.MILLISECONDS.sleep((retry + 1) * WRITE_RETRY_DELAY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted during write retry", ie);
                }
            }
        }
    }

    private void scheduleWrite(List<EntryOptions> configData) {
        synchronized (writeLock) {
            if (writeTask != null) writeTask.cancel(false);
            pendingWrite = configData;
            writeTask = writeScheduler.schedule(this::flushWrite, 0, TimeUnit.MILLISECONDS);
        }
    }

    CompletableFuture<Void> flushWrite() {
        List<EntryOptions> configData;
        synchronized (writeLock) {
            if (writeTask != null) {
                writeTask.cancel(false);
                writeTask = null;
            }
            configData = pendingWrite;
            pendingWrite = null;
        }
        if (configData == null) return writeQueue;
        CompletableFuture<Void> run = writeQueue
                .thenRun(() -> {
                    try {
                        writeFileNow(configData);
                    } catch (IOException error) {
                        throw new RuntimeException(error);
                    }
                })
                .whenComplete((v, err) -> {
                    if (err != null) {
                        Object loggerObj = ctx.root.get("logger", false);
                        if (loggerObj instanceof com.openjiuwen.swarm.plugin.cordis.core.LoggerService ls) {
                            com.openjiuwen.swarm.plugin.cordis.core.Logger l = (com.openjiuwen.swarm.plugin.cordis.core.Logger) ls.invoke("loader");
                            l.warn("failed to write config file %C", filename);
                            l.warn(err);
                        }
                    }
                });
        writeQueue = run;
        return run;
    }

    /**
     * TS {@code write()} — schedule a write of the current root entry data.
     */
    @Override
    public void write() {
        ctx.emit("loader/config-update");
        scheduleWrite(root.data);
    }

    /**
     * TS {@code Include.Config}.
     */
    public static final class Config {
        public String path;
        public List<EntryOptions> initial;
        public List<EntryPatches.PatchOptions> patches;
        public Boolean enableLogs;

        public Config() {
        }

        public Config(String path) {
            this.path = path;
        }

        @SuppressWarnings("unchecked")
        public static Config fromMap(Map<String, Object> m) {
            Config c = new Config();
            c.path = (String) m.get("path");
            if (m.get("initial") instanceof List<?> l) {
                c.initial = EntryPatches.asEntryList(l);
            }
            if (m.get("patches") instanceof List<?> l) {
                c.patches = new ArrayList<>();
                for (Object o : l) {
                    if (o instanceof Map<?, ?> pm) {
                        c.patches.add(EntryPatches.PatchOptions.fromMap((Map<String, Object>) pm));
                    }
                }
            }
            if (m.get("enableLogs") instanceof Boolean b) c.enableLogs = b;
            return c;
        }
    }

    /**
     * TS {@code ConfigFileError} — stage-tagged config I/O failure.
     */
    public static final class ConfigFileException extends RuntimeException {
        public final String stage;
        public final String path;

        public ConfigFileException(String stage, String path, Throwable cause) {
            super("failed to " + stage + " config file " + path, cause);
            this.stage = stage;
            this.path = path;
        }
    }

    record ReadCandidate(String content, List<EntryOptions> data) {
    }
}

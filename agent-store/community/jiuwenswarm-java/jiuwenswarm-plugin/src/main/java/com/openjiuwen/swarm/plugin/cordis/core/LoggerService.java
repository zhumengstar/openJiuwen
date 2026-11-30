package com.openjiuwen.swarm.plugin.cordis.core;

import com.openjiuwen.swarm.plugin.cordis.utils.Hyphenate;

import java.lang.ref.WeakReference;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * TS {@code class LoggerService} — the callable logger service. In TS it's
 * both a {@link Service} and a function ({@code ctx.logger(name)} returns a
 * per-name {@link Logger}). In Java it implements {@link FunctionalService}
 * with {@link #invoke(Object...)} returning the {@link Logger} (SKILL §3.3,
 * divergence #3 — {@code ctx.logger()} → {@code ctx.logger().invoke(name)}).
 *
 * <p>Preserves the default exporter (pushes to a FIFO-capped
 * {@link #buffer} of size {@link #bufferSize}) and the caller-based name
 * resolution ({@link Invocation#currentCaller()}).
 */
public final class LoggerService extends Service implements FunctionalService {

    public final List<Logger.Message> buffer = new CopyOnWriteArrayList<>();
    public final Map<Integer, Logger.Exporter> exporters = new java.util.concurrent.ConcurrentHashMap<>();
    final AtomicInteger _snMessage = new AtomicInteger(0);
    final AtomicInteger _snExporter = new AtomicInteger(0);
    public int bufferSize = 1000;

    public LoggerService(Context ctx) {
        super(ctx, "logger");
        // The default exporter — pushes to buffer with FIFO drop.
        exporter(new BaseExporter());
    }

    @Override
    protected Disposable<?> init() {
        return null;
    }

    /**
     * TS {@code [symbols.invoke](name)} — return a {@link Logger} configured
     * from the intercept chain. Caller context comes from
     * {@link Invocation#currentCaller()}.
     */
    @Override
    public Object invoke(Object... args) {
        String name = args.length > 0 && args[0] instanceof String s ? s : null;
        LoggerService.Intercept config = resolveInterceptConfig();
        Context caller = Invocation.currentCaller();
        Fiber fiber = (caller != null ? caller : this.ctx).fiber();
        if (name == null) name = config.name;
        if (name == null) name = Hyphenate.hyphenate(fiber.name());
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("fiber", new WeakReference<>(fiber));
        return new Logger(name, config.level, meta, this);
    }

    /**
     * TS {@code exporter(exporter)}.
     */
    public AsyncDisposable exporter(Logger.Exporter exporter) {
        return ctx.effect(() -> {
            int id = _snExporter.incrementAndGet();
            exporters.put(id, exporter);
            final int fid = id;
            return (Disposable<java.util.concurrent.CompletableFuture<Void>>)
                    () -> {
                        exporters.remove(fid);
                        return java.util.concurrent.CompletableFuture.completedFuture(null);
                    };
        }, "ctx.logger.exporter()");
    }

    /**
     * Convenience: {@code ctx.logger.error(...)} → {@code invoke().error(...)}.
     */
    public void error(Object... args) {
        ((Logger) invoke()).error(args);
    }

    public void info(Object... args) {
        ((Logger) invoke()).info(args);
    }

    public void warn(Object... args) {
        ((Logger) invoke()).warn(args);
    }

    public void debug(Object... args) {
        ((Logger) invoke()).debug(args);
    }

    @SuppressWarnings("unchecked")
    private Intercept resolveInterceptConfig() {
        Map<String, Object> intercept = this.ctx.intercept;
        java.util.List<Map<String, Object>> configs = new java.util.ArrayList<>();
        if (intercept != null && intercept.containsKey("logger")) {
            Object v = intercept.get("logger");
            if (v instanceof Map<?, ?> m) configs.add((Map<String, Object>) m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map<String, Object> c : configs) out.putAll(c);
        String name = out.containsKey("name") ? (String) out.get("name") : null;
        Integer level = out.containsKey("level") ? (Integer) out.get("level") : null;
        return new Intercept(name, level);
    }

    /**
     * TS {@code LoggerService.Intercept}.
     */
    public record Intercept(String name, Integer level) {
    }

    /**
     * The default in-memory exporter.
     */
    private final class BaseExporter implements Logger.Exporter {
        private Object colors = 3;
        private int maxLength = 10240;
        private Map<String, Integer> levels = null;
        private Map<String, Logger.Formatter> formatters = null;

        @Override
        public Object colors() {
            return colors;
        }

        @Override
        public void colors(Object c) {
            this.colors = c;
        }

        @Override
        public int maxLength() {
            return maxLength;
        }

        @Override
        public void maxLength(int n) {
            this.maxLength = n;
        }

        @Override
        public Map<String, Integer> levels() {
            return levels;
        }

        @Override
        public void levels(Map<String, Integer> l) {
            this.levels = l;
        }

        @Override
        public Map<String, Logger.Formatter> formatters() {
            return formatters;
        }

        @Override
        public void formatters(Map<String, Logger.Formatter> f) {
            this.formatters = f;
        }

        @Override
        public void export(Logger.Message message) {
            buffer.add(message);
            int overflow = buffer.size() - bufferSize;
            if (overflow == 1) {
                buffer.remove(0);
            } else if (overflow > 1) {
                // CopyOnWriteArrayList doesn't support removeRange; do bulk via subList
                for (int i = 0; i < overflow; i++) buffer.remove(0);
            }
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.filter.ThresholdFilter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.Layout;
import ch.qos.logback.core.encoder.LayoutWrappingEncoder;
import ch.qos.logback.core.filter.Filter;
import ch.qos.logback.core.rolling.FixedWindowRollingPolicy;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.SizeBasedTriggeringPolicy;
import ch.qos.logback.core.spi.FilterReply;
import ch.qos.logback.core.util.FileSize;

/**
 * Logger initialization for the {@code jiuwenswarm} logger tree, mirroring
 * {@code setup_logger} in {@code jiuwenswarm/common/utils.py}.
 *
 * <p>Configures the SLF4J/Logback root logger "jiuwenswarm" with:
 * <ul>
 *   <li>Per-component file appenders ({@code gateway.log}, {@code channel.log},
 *       {@code agent_server.log}, {@code permissions.log}) routed by logger name</li>
 *   <li>An aggregate {@code full.log}</li>
 *   <li>A console appender</li>
 * </ul>
 * All messages are masked by {@link SensitiveDataFilter.SanitizingMessageConverter}
 * which replaces the {@code %msg} token in each encoder's pattern.
 *
 * @since 0.2.0
 */
public final class LoggingSetup {
    private LoggingSetup() {
    }

    private static final Logger LOG = LoggerFactory.getLogger(LoggingSetup.class);

    private static final String ROOT_LOGGER_NAME = "jiuwenswarm";
    private static final String LOG_FILE_MAX_BYTES_PROPERTY = "20MB";
    private static final int LOG_FILE_BACKUP_COUNT = 20;

    /** Container for logging level configuration, mirroring Python's {@code LoggingLevels}. */
    public record LoggingLevels(
            Level logger,
            Level console,
            Level gateway,
            Level channel,
            Level agentServer,
            Level full) {
    }

    // ---------- public API ----------

    /**
     * Configure the {@code jiuwenswarm} logger tree. Idempotent: previously
     * attached appenders are closed and removed first.
     *
     * @param logLevelOverride if non-null, every component uses this level; if
     *                         null, levels are resolved from {@code config.yaml}
     */
    public static synchronized void setupLogger(String logLevelOverride) {
        Path logsRoot = Paths.getLogsDir();
        try {
            Files.createDirectories(logsRoot);
        } catch (java.io.IOException e) {
            LOG.warn("Failed to create logs dir {}: {}", logsRoot, e.getMessage());
        }

        LoggingLevels levels = resolveLoggingLevels(logLevelOverride);
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        ch.qos.logback.classic.Logger root = context.getLogger(ROOT_LOGGER_NAME);
        root.setLevel(levels.logger());
        root.setAdditive(false);

        Iterator<Appender<ILoggingEvent>> it = root.iteratorForAppenders();
        while (it.hasNext()) {
            Appender<ILoggingEvent> a = it.next();
            a.stop();
        }
        root.detachAndStopAllAppenders();

        String pattern = "%d{yyyy-MM-dd HH:mm:ss.SSS} %-5level %logger: %msg%n";
        root.addAppender(buildFileAppender(context, logsRoot, "gateway.log", levels.gateway(),
                new ComponentNameFilter("gateway"), pattern));
        root.addAppender(buildFileAppender(context, logsRoot, "channel.log", levels.channel(),
                new ComponentNameFilter("channel"), pattern));
        root.addAppender(buildFileAppender(context, logsRoot, "agent_server.log", levels.agentServer(),
                new CompositeFilter(List.of(
                        new ComponentNameFilter("agent_server"),
                        new ComponentNameFilter("permissions"))),
                pattern));
        root.addAppender(buildFileAppender(context, logsRoot, "full.log", levels.full(), null, pattern));
        root.addAppender(buildFileAppender(context, logsRoot, "permissions.log", levels.agentServer(),
                new ComponentNameFilter("permissions"), "%msg%n"));

        ConsoleAppender<ILoggingEvent> console = new ConsoleAppender<>();
        console.setContext(context);
        console.setName("console");
        console.setEncoder(buildEncoder(context, pattern));
        console.start();
        root.addAppender(console);
    }

    /** Convenience overload (Python default: no override). */
    public static void setupLogger() {
        setupLogger(null);
    }

    /**
     * Close all jiuwenswarm log handlers to release file locks.
     *
     * <p>Needed before deleting the workspace directory in init {@code -f} mode,
     * because {@link #setupLogger()} opens log files. Mirrors Python's
     * {@code _close_log_handlers}.
     */
    public static void closeLogHandlers() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        ch.qos.logback.classic.Logger root = context.getLogger(ROOT_LOGGER_NAME);
        Iterator<Appender<ILoggingEvent>> it = root.iteratorForAppenders();
        while (it.hasNext()) {
            Appender<ILoggingEvent> a = it.next();
            try {
                a.stop();
            } catch (Exception ignored) {
                // best-effort
            }
        }
        root.detachAndStopAllAppenders();
    }

    // ---------- level resolution ----------

    @SuppressWarnings("unchecked")
    private static LoggingLevels resolveLoggingLevels(String override) {
        Map<String, Object> cfg = loadLoggingConfigFromYaml();
        Level base = parseLevel(asString(cfg.get("level")), Level.INFO);

        Level gateway = coerce(cfg, "gateway", base);
        Level channel = coerce(cfg, "channel", base);
        Level agentServer = coerce(cfg, "agent_server", base);
        Level full = coerce(cfg, "full", base);
        Level console = coerce(cfg, "console_level", base);

        String envConsole = System.getenv("LOG_LEVEL");
        if (envConsole != null && !envConsole.isEmpty()) {
            console = parseLevel(envConsole, console);
        }

        Level loggerLevel;
        if (override != null) {
            Level v = parseLevel(override, Level.INFO);
            console = gateway = channel = agentServer = full = v;
            loggerLevel = v;
        } else {
            loggerLevel = lowestOf(gateway, channel, agentServer, full);
        }
        return new LoggingLevels(loggerLevel, console, gateway, channel, agentServer, full);
    }

    private static Level coerce(Map<String, Object> cfg, String key, Level base) {
        Object v = cfg.get(key);
        if (v == null) {
            return base;
        }
        return parseLevel(asString(v), base);
    }

    private static Level parseLevel(String name, Level defaultLevel) {
        if (name == null || name.isEmpty()) {
            return defaultLevel;
        }
        return Level.valueOf(name.trim().toUpperCase());
    }

    private static Level lowestOf(Level a, Level b, Level c, Level d) {
        return Level.toLevel(Math.min(
                Math.min(a.toInt(), b.toInt()),
                Math.min(c.toInt(), d.toInt())));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadLoggingConfigFromYaml() {
        try {
            Path cf = Paths.getConfigFile();
            if (!Files.exists(cf)) {
                return Map.of();
            }
            try (java.io.InputStream in = Files.newInputStream(cf)) {
                Yaml yaml = new Yaml();
                Object loaded = yaml.load(in);
                if (!(loaded instanceof Map)) {
                    return Map.of();
                }
                Object raw = ((Map<String, Object>) loaded).get("logging");
                if (raw instanceof Map) {
                    return new LinkedHashMap<>((Map<String, Object>) raw);
                }
            }
        } catch (Exception e) {
            LOG.error("load logging config failed, caused by={}", e.getMessage());
        }
        return Map.of();
    }

    private static String asString(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    // ---------- component classification ----------

    private static String logComponentFromLoggerName(String name) {
        if (name == null) {
            return "gateway";
        }
        if (name.startsWith("jiuwenswarm.channels")) {
            return "channel";
        }
        if (name.startsWith("jiuwenswarm.agents.harness.common.rails.permissions")) {
            return "permissions";
        }
        if (name.startsWith("openjiuwen.harness.security")
                || name.startsWith("openjiuwen.harness.rails.security")) {
            return "permissions";
        }
        if (name.startsWith("jiuwenswarm.agents") || name.startsWith("jiuwenswarm.server")) {
            return "agent_server";
        }
        return "gateway";
    }

    // ---------- Logback filters ----------

    /** Filter that admits events whose logger name maps to a given component. */
    public static final class ComponentNameFilter extends Filter<ILoggingEvent> {
        private final String component;

        public ComponentNameFilter(String component) {
            this.component = component;
        }

        @Override
        public FilterReply decide(ILoggingEvent event) {
            return component.equals(logComponentFromLoggerName(event.getLoggerName()))
                    ? FilterReply.ACCEPT
                    : FilterReply.DENY;
        }
    }

    /** Composite filter that accepts when any constituent filter accepts. */
    public static final class CompositeFilter extends Filter<ILoggingEvent> {
        private final List<Filter<ILoggingEvent>> filters;

        public CompositeFilter(List<Filter<ILoggingEvent>> filters) {
            this.filters = filters;
        }

        @Override
        public FilterReply decide(ILoggingEvent event) {
            for (Filter<ILoggingEvent> f : filters) {
                if (f.decide(event) == FilterReply.ACCEPT) {
                    return FilterReply.ACCEPT;
                }
            }
            return FilterReply.DENY;
        }
    }

    // ---------- Logback appenders / encoders ----------

    /**
     * Custom {@link PatternLayout} that injects the sanitizing {@code %msg}
     * converter so that every logged message passes through
     * {@link SensitiveDataFilter#sanitize(String)} before emission.
     */
    private static final class SanitizingPatternLayout extends PatternLayout {
        @Override
        public Map<String, java.util.function.Supplier<ch.qos.logback.core.pattern.DynamicConverter>> getInstanceConverterMap() {
            Map<String, java.util.function.Supplier<ch.qos.logback.core.pattern.DynamicConverter>> map =
                    new LinkedHashMap<>(super.getInstanceConverterMap());
            map.put("msg", SensitiveDataFilter.SanitizingMessageConverter::new);
            return map;
        }
    }

    private static LayoutWrappingEncoder<ILoggingEvent> buildEncoder(LoggerContext context, String pattern) {
        SanitizingPatternLayout layout = new SanitizingPatternLayout();
        layout.setContext(context);
        layout.setPattern(pattern);
        layout.start();

        LayoutWrappingEncoder<ILoggingEvent> encoder = new LayoutWrappingEncoder<>();
        encoder.setContext(context);
        encoder.setLayout(layout);
        encoder.start();
        return encoder;
    }

    private static Appender<ILoggingEvent> buildFileAppender(
            LoggerContext context,
            Path logsRoot,
            String filename,
            Level level,
            Filter<ILoggingEvent> nameFilter,
            String pattern) {
        RollingFileAppender<ILoggingEvent> appender = new RollingFileAppender<>();
        appender.setContext(context);
        appender.setName(filename);
        appender.setFile(logsRoot.resolve(filename).toString());
        appender.setEncoder(buildEncoder(context, pattern));

        SizeBasedTriggeringPolicy<ILoggingEvent> triggering = new SizeBasedTriggeringPolicy<>();
        triggering.setContext(context);
        triggering.setMaxFileSize(FileSize.valueOf(LOG_FILE_MAX_BYTES_PROPERTY));
        triggering.start();
        appender.setTriggeringPolicy(triggering);

        FixedWindowRollingPolicy rolling = new FixedWindowRollingPolicy();
        rolling.setContext(context);
        rolling.setParent(appender);
        rolling.setFileNamePattern(logsRoot.resolve(filename + ".%i.log").toString());
        rolling.setMinIndex(1);
        rolling.setMaxIndex(LOG_FILE_BACKUP_COUNT);
        rolling.start();
        appender.setRollingPolicy(rolling);

        // ThresholdFilter (not LevelFilter) so events at or above `level` pass through,
        // matching Python's logging.Handler.setLevel threshold semantics.
        ThresholdFilter levelFilter = new ThresholdFilter();
        levelFilter.setContext(context);
        levelFilter.setLevel(level.toString());
        levelFilter.start();
        appender.addFilter(levelFilter);
        if (nameFilter != null) {
            nameFilter.setContext(context);
            nameFilter.start();
            appender.addFilter(nameFilter);
        }
        appender.start();
        return appender;
    }
}

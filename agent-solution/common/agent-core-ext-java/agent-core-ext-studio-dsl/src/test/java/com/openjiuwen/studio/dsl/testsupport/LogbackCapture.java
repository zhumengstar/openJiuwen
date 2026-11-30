/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.testsupport;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Test-only logback capture for asserting WARN / graph routing lines without duplicating
 * attach/detach boilerplate across tests (clone-detection / open-source snippet hygiene).
 *
 * @since 0.1.2
 */
public final class LogbackCapture implements AutoCloseable {
    private final Logger logger;
    private final ListAppender<ILoggingEvent> appender;

    private LogbackCapture(Logger logger, ListAppender<ILoggingEvent> appender) {
        this.logger = logger;
        this.appender = appender;
    }

    /**
     * Start capturing on a named logger.
     *
     * @param loggerName slf4j / logback logger name
     * @return capture handle
     */
    public static LogbackCapture start(String loggerName) {
        return start(LoggerFactory.getLogger(Objects.requireNonNull(loggerName, "loggerName")));
    }

    /**
     * Start capturing on a class logger.
     *
     * @param type logger class
     * @return capture handle
     */
    public static LogbackCapture start(Class<?> type) {
        return start(LoggerFactory.getLogger(Objects.requireNonNull(type, "type")));
    }

    /**
     * Start capturing on an existing slf4j logger (must be logback classic).
     *
     * @param slf4jLogger logger from {@link LoggerFactory}
     * @return capture handle
     */
    public static LogbackCapture start(org.slf4j.Logger slf4jLogger) {
        if (!(slf4jLogger instanceof Logger logback)) {
            throw new IllegalStateException("expected ch.qos.logback.classic.Logger");
        }
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logback.addAppender(appender);
        return new LogbackCapture(logback, appender);
    }

    /**
     * Snapshot of formatted log lines captured so far.
     *
     * @return copy of messages
     */
    public List<String> lines() {
        List<String> out = new ArrayList<>(appender.list.size());
        for (ILoggingEvent event : appender.list) {
            out.add(event.getFormattedMessage());
        }
        return out;
    }

    @Override
    public void close() {
        logger.detachAppender(appender);
        appender.stop();
    }
}

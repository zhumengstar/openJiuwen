package com.openjiuwen.swarm.plugin.cordis.core;

/**
 * TS {@code const enum LoggerLevel}.
 */
public enum LoggerLevel {
    ERROR(0),
    WARN(1),
    INFO(2),
    DEBUG(3);

    public final int level;

    LoggerLevel(int level) {
        this.level = level;
    }
}

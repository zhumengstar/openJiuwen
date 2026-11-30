/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team;

/**
 * Team module exception hierarchy.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/team/exceptions.py}.
 */
public final class TeamExceptions {

    private TeamExceptions() {
    }

    /** Team base exception. */
    public static class TeamError extends RuntimeException {
        public TeamError(String message) {
            super(message);
        }

        public TeamError(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Team creation failed. */
    public static class TeamCreateError extends TeamError {
        public TeamCreateError(String message) {
            super(message);
        }

        public TeamCreateError(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Team recovery failed. */
    public static class TeamRecoverError extends TeamError {
        public TeamRecoverError(String message) {
            super(message);
        }

        public TeamRecoverError(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Team interaction failed. */
    public static class TeamInteractError extends TeamError {
        public TeamInteractError(String message) {
            super(message);
        }

        public TeamInteractError(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Team configuration error. */
    public static class TeamConfigError extends TeamError {
        public TeamConfigError(String message) {
            super(message);
        }

        public TeamConfigError(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Team monitor error. */
    public static class TeamMonitorError extends TeamError {
        public TeamMonitorError(String message) {
            super(message);
        }

        public TeamMonitorError(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Team session error. */
    public static class TeamSessionError extends TeamError {
        public TeamSessionError(String message) {
            super(message);
        }

        public TeamSessionError(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Team storage error. */
    public static class TeamStorageError extends TeamError {
        public TeamStorageError(String message) {
            super(message);
        }

        public TeamStorageError(String message, Throwable cause) {
            super(message, cause);
        }
    }
}

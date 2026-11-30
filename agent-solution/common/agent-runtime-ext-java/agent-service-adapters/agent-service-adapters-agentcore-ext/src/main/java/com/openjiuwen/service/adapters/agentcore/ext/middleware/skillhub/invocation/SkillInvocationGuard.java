/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubCloseables;

import java.time.Duration;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Directory usage protection for SkillHub invocations.
 *
 * <p>Top-level invocations take a directory usage permit and expose an active context to child work.
 * Ordinary invocations for one Agent may run concurrently; publication still waits for every
 * directory usage before swapping content.</p>
 *
 * @since 2026-10-23
 */
public final class SkillInvocationGuard {
    private final DirectoryUsageSource directories;
    private final Duration waitTimeout;

    /**
     * Creates a guard that is not bound to a directory publisher. Invocations still expose an
     * active context for dispatched child work, but never wait for an Agent slot.
     */
    public SkillInvocationGuard() {
        this(timeout -> () -> {
        }, Duration.ofSeconds(60));
    }

    /**
     * Creates a guard that takes a directory usage permit before exposing the active context.
     *
     * @param directories source of directory usage permits
     * @param waitTimeout longest time an invocation may wait for a directory permit; must be positive
     */
    public SkillInvocationGuard(DirectoryUsageSource directories, Duration waitTimeout) {
        this.directories = Objects.requireNonNull(directories, "directories");
        this.waitTimeout = Objects.requireNonNull(waitTimeout, "waitTimeout");
        if (waitTimeout.isNegative() || waitTimeout.isZero()) {
            throw new IllegalArgumentException("Invocation timeout must be positive");
        }
    }

    /**
     * Opens a top-level invocation for the agent.
     *
     * @param agent Core agent, or a DeepAgent wrapper around one
     * @return usage handle the caller must close
     */
    public InvocationUsage begin(Object agent) {
        return begin(agent, null);
    }

    /**
     * Opens an invocation that reuses an inherited context, so dispatched child work cannot outlive
     * its parent.
     *
     * @param agent Core agent, or a DeepAgent wrapper around one
     * @param inherited context captured by the enclosing invocation, or null for a top-level call
     * @return usage handle the caller must close
     */
    public InvocationUsage begin(Object agent, InvocationContext inherited) {
        return beginInternal(agent, inherited, () -> () -> {
        });
    }

    /**
     * The optional sandbox/business resource is acquired after the directory usage.
     *
     * @param agent Core agent, or a DeepAgent wrapper around one
     * @param inherited context captured by the enclosing invocation; must be null for a top-level call
     * @param resource optional business resource acquired after the directory permit
     * @return usage handle the caller must close
     */
    public InvocationUsage begin(Object agent, InvocationContext inherited, Supplier<AutoCloseable> resource) {
        if (inherited != null) {
            throw new IllegalArgumentException("Nested invocation must reuse its inherited execution resource");
        }
        return beginInternal(agent, null, resource);
    }

    private InvocationUsage beginInternal(Object agent, InvocationContext inherited, Supplier<AutoCloseable> resource) {
        Objects.requireNonNull(agent, "agent");
        InvocationContext context = inherited;
        if (context == null) {
            AutoCloseable directory = directories.acquire(waitTimeout);
            try {
                AutoCloseable executionResource = Objects.requireNonNull(resource.get(), "execution resource");
                context = new InvocationContext(() -> {
                    try {
                        executionResource.close();
                    } finally {
                        directory.close();
                    }
                });
            } catch (RuntimeException | Error failure) {
                SkillHubCloseables.closeSuppressing(directory, failure);
                throw failure;
            }
        }
        try {
            return context.retain(agent);
        } catch (RuntimeException | Error failure) {
            if (inherited == null) {
                context.closeIfUnused();
            }
            throw failure;
        }
    }

    /**
     * Source of the directory usage permit.
     *
     * @since 2026-10-23
     */
    @FunctionalInterface
    public interface DirectoryUsageSource {
        /**
         * Acquires one directory usage permit for the requested wait duration.
         *
         * @param timeout maximum time to wait for an available permit
         * @return closeable usage permit
         * @throws RuntimeException when the caller is interrupted while waiting or no permit becomes available
         *     in time; implementations wrap such checked failures in an unchecked exception
         */
        AutoCloseable acquire(Duration timeout);
    }

    /**
     * Shared directory and execution resource held by a top-level invocation and its dispatched
     * children.
     *
     * @since 2026-10-23
     */
    public static final class InvocationContext {
        private final AutoCloseable directory;
        private final Map<Object, Integer> participants = new IdentityHashMap<>();
        private int uses;
        private boolean closed;

        private InvocationContext(AutoCloseable directory) {
            this.directory = Objects.requireNonNull(directory, "directory");
        }

        /**
         * Retains this context for one participant of the invocation.
         *
         * @param agent Core agent participating in this invocation
         * @return usage handle the caller must close
         */
        public synchronized InvocationUsage retain(Object agent) {
            if (closed) {
                throw new IllegalStateException("Invocation context is already closed");
            }
            participants.merge(agent, 1, Integer::sum);
            uses++;
            return new InvocationUsage(this, agent);
        }

        private synchronized void release(Object agent) {
            if (uses == 0) {
                throw new IllegalStateException("Invocation context is already closed");
            }
            int remaining = participants.merge(agent, -1, Integer::sum);
            if (remaining == 0) {
                participants.remove(agent);
            }
            uses--;
            closeIfUnused();
        }

        private synchronized void closeIfUnused() {
            if (uses == 0 && !closed) {
                closed = true;
                participants.clear();
                SkillHubCloseables.close(directory).ifPresent(failure -> {
                    throw new IllegalStateException("Could not release directory usage", failure);
                });
            }
        }
    }

    /**
     * Handle for one participant of an invocation; closing it releases the last reference it owns.
     *
     * @since 2026-10-23
     */
    public static final class InvocationUsage implements AutoCloseable {
        private final InvocationContext context;
        private final Object agent;
        private final AtomicBoolean closed = new AtomicBoolean();

        private InvocationUsage(InvocationContext context, Object agent) {
            this.context = context;
            this.agent = agent;
        }

        /**
         * Exposes the context so tools can pass it to work they dispatch on other threads.
         *
         * @return context owned by this usage
         */
        public InvocationContext context() {
            return context;
        }

        /**
         * Retains an extra usage on the same context; the caller owns the returned handle.
         *
         * @return retained usage handle
         */
        public InvocationUsage retain() {
            if (closed.get()) {
                throw new IllegalStateException("Invocation usage is already closed");
            }
            return context.retain(agent);
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                context.release(agent);
            }
        }
    }
}

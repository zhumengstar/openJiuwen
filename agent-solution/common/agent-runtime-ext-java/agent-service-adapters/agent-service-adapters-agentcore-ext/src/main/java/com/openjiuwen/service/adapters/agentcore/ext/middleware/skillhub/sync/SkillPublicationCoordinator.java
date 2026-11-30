/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Coordinates a managed directory across complete invocations and publication.
 * Tokens belong to an invocation, not a thread, and can be released on another thread.
 *
 * @since 2026-10-23
 */
public final class SkillPublicationCoordinator {
    private final ReentrantLock lock = new ReentrantLock(true);
    private final Condition changed = lock.newCondition();
    private int readers;
    private int waitingPublishers;
    private boolean publishing;
    private boolean ready;
    private boolean stopping;
    private Throwable failure;

    /**
     * Takes a directory usage permit with the default wait.
     *
     * @return permit the caller must close
     * @throws InterruptedException while waiting
     * @throws TimeoutException when no permit becomes available
     */
    public DirectoryUsage acquireUsage() throws InterruptedException, TimeoutException {
        return acquireUsage(Duration.ofSeconds(60));
    }

    /**
     * Takes a directory usage permit, bounded by the given timeout.
     *
     * @param timeout longest time to wait
     * @return permit the caller must close
     * @throws InterruptedException while waiting
     * @throws TimeoutException when the wait expires
     */
    public DirectoryUsage acquireUsage(Duration timeout) throws InterruptedException, TimeoutException {
        long remaining = timeoutNanos(timeout);
        lock.lockInterruptibly();
        try {
            for (;;) {
                requireHealthy();
                if (ready && !publishing && waitingPublishers == 0) {
                    readers++;
                    return new DirectoryUsage(new UsageGroup());
                }
                if (remaining <= 0) {
                    throw new TimeoutException("Managed skill directory is not available");
                }
                remaining = changed.awaitNanos(remaining);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Stops admitting independent readers as soon as a publisher starts waiting.
     *
     * @param timeout longest time to wait for readers to drain
     * @return permit that blocks new readers, empty when the wait expired
     * @throws InterruptedException while waiting for readers to drain
     */
    public Optional<PublicationPermit> awaitPublication(Duration timeout) throws InterruptedException {
        long remaining = timeoutNanos(timeout);
        lock.lockInterruptibly();
        try {
            waitingPublishers++;
            try {
                for (;;) {
                    requireHealthy();
                    if (ready && !publishing && readers == 0) {
                        publishing = true;
                        return Optional.of(new PublicationPermit());
                    }
                    if (remaining <= 0) {
                        return Optional.empty();
                    }
                    remaining = changed.awaitNanos(remaining);
                }
            } finally {
                waitingPublishers--;
                changed.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Called only after ownership, recovery and manifest verification succeed.
     */
    public void markReady() {
        lock.lock();
        try {
            requireHealthy();
            ready = true;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * A broken local transaction must never be treated as an ordinary Hub outage.
     *
     * @param cause failure that made publication impossible
     */
    public void block(Throwable cause) {
        lock.lock();
        try {
            ready = false;
            failure = Objects.requireNonNull(cause, "cause");
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    public boolean isReady() {
        lock.lock();
        try {
            return ready && !stopping && failure == null;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Stop admission and retain process ownership until all actual users have drained.
     *
     * @param timeout longest time to wait for in-flight usage to end
     * @return true when every usage was released in time
     * @throws InterruptedException while waiting for usage to end
     */
    boolean awaitShutdown(Duration timeout) throws InterruptedException {
        long remaining = timeoutNanos(timeout);
        lock.lockInterruptibly();
        try {
            stopping = true;
            ready = false;
            changed.signalAll();
            while (readers != 0 || publishing) {
                if (remaining <= 0) {
                    return false;
                }
                remaining = changed.awaitNanos(remaining);
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    void requirePermit(PublicationPermit permit) {
        lock.lock();
        try {
            requireHealthy();
            if (permit == null || permit.owner() != this || permit.closed.get() || !publishing) {
                throw new IllegalStateException("An active directory publication permit is required");
            }
        } finally {
            lock.unlock();
        }
    }

    private void requireHealthy() {
        if (failure != null) {
            throw new IllegalStateException("Managed skill directory recovery or publication failed", failure);
        }
        if (stopping) {
            throw new IllegalStateException("Managed skill directory lifecycle is stopping");
        }
    }

    private static long timeoutNanos(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must not be negative");
        }
        return timeout.toNanos();
    }

    private static final class UsageGroup {
        private int references = 1;
    }

    /**
     * Read usage on the published directory; closing the last inherited participant releases it.
     *
     * @since 2026-10-23
     */
    public final class DirectoryUsage implements AutoCloseable {
        private final UsageGroup group;
        private final AtomicBoolean closed = new AtomicBoolean();

        private DirectoryUsage(UsageGroup group) {
            this.group = group;
        }

        /**
         * Inherit an existing invocation even while a publisher is draining readers.
         *
         * @return additional usage on the same context, owned by the caller
         */
        public DirectoryUsage retain() {
            lock.lock();
            try {
                if (closed.get()) {
                    throw new IllegalStateException("Directory usage is already closed");
                }
                group.references++;
                return new DirectoryUsage(group);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void close() {
            lock.lock();
            try {
                if (closed.compareAndSet(false, true) && --group.references == 0) {
                    readers--;
                    changed.signalAll();
                }
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Exclusive publication permit; closing it allows directory readers to resume.
     *
     * @since 2026-10-23
     */
    public final class PublicationPermit implements AutoCloseable {
        private final AtomicBoolean closed = new AtomicBoolean();

        private PublicationPermit() {
        }

        private SkillPublicationCoordinator owner() {
            return SkillPublicationCoordinator.this;
        }

        @Override
        public void close() {
            lock.lock();
            try {
                if (closed.compareAndSet(false, true)) {
                    publishing = false;
                    changed.signalAll();
                }
            } finally {
                lock.unlock();
            }
        }
    }
}

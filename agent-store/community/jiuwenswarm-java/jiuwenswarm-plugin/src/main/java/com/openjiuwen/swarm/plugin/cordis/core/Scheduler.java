package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Injectable scheduler — every {@code setTimeout}/{@code setInterval} call
 * site goes through {@code ctx.scheduler()} (SKILL §4.3). {@link RealScheduler}
 * wraps a {@link ScheduledThreadPoolExecutor}; {@link FakeScheduler} advances
 * a virtual clock on the test thread so fiber-state sequencing is deterministic.
 */
public interface Scheduler {

    /**
     * Schedule {@code task} to run after {@code delayMillis}. Returns a
     * {@link Cancellable} that cancels the pending task.
     */
    Cancellable setTimeout(Runnable task, long delayMillis);

    /**
     * Schedule {@code task} to run repeatedly every {@code delayMillis}.
     * Returns a {@link Cancellable} that stops the repetition.
     */
    Cancellable setInterval(Runnable task, long delayMillis);

    /**
     * A {@code CompletableFuture} that completes after {@code delayMillis}.
     */
    CompletableFuture<Void> delay(long delayMillis);

    /**
     * Current virtual (or wall) time in milliseconds.
     */
    long now();

    interface Cancellable {
        void cancel();
    }

    final class RealScheduler implements Scheduler {
        private final ScheduledThreadPoolExecutor exec =
                new ScheduledThreadPoolExecutor(1, r -> {
                    Thread t = new Thread(r, "cordis-scheduler");
                    t.setDaemon(true);
                    return t;
                });

        @Override
        public Cancellable setTimeout(Runnable task, long delayMillis) {
            ScheduledFuture<?> f = exec.schedule(task, delayMillis, TimeUnit.MILLISECONDS);
            return () -> f.cancel(false);
        }

        @Override
        public Cancellable setInterval(Runnable task, long delayMillis) {
            ScheduledFuture<?> f = exec.scheduleAtFixedRate(task, delayMillis, delayMillis, TimeUnit.MILLISECONDS);
            return () -> f.cancel(false);
        }

        @Override
        public CompletableFuture<Void> delay(long delayMillis) {
            CompletableFuture<Void> fut = new CompletableFuture<>();
            ScheduledFuture<?> f = exec.schedule(() -> fut.complete(null), delayMillis, TimeUnit.MILLISECONDS);
            fut.whenComplete((v, e) -> f.cancel(false));
            return fut;
        }

        @Override
        public long now() {
            return System.currentTimeMillis();
        }
    }

    /**
     * A virtual-clock scheduler for tests. Tasks are stored in time-order
     * and run synchronously when {@link #advance(long)} is called. This
     * mirrors vitest's {@code vi.useFakeTimers()} + {@code vi.advanceTimersByTimeAsync()}.
     */
    final class FakeScheduler implements Scheduler {
        private final java.util.PriorityQueue<Task> queue = new java.util.PriorityQueue<>();
        private long now = 0;

        @Override
        public Cancellable setTimeout(Runnable task, long delayMillis) {
            java.util.concurrent.atomic.AtomicBoolean flag =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            Task t = new Task(now + delayMillis, task, false, 0, flag);
            queue.add(t);
            return () -> flag.set(true);
        }

        @Override
        public Cancellable setInterval(Runnable task, long delayMillis) {
            java.util.concurrent.atomic.AtomicBoolean flag =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            Task t = new Task(now + delayMillis, task, true, delayMillis, flag);
            queue.add(t);
            return () -> flag.set(true);
        }

        @Override
        public CompletableFuture<Void> delay(long delayMillis) {
            CompletableFuture<Void> fut = new CompletableFuture<>();
            setTimeout(() -> fut.complete(null), delayMillis);
            return fut;
        }

        @Override
        public long now() {
            return now;
        }

        /**
         * TS {@code vi.runAllTimersAsync()} — run all queued tasks until empty.
         */
        public void runAllTimers() {
            while (!queue.isEmpty()) {
                Task t = queue.poll();
                if (t.cancelled.get()) continue;
                now = t.time;
                t.action.run();
                if (t.repeating && !t.cancelled.get()) {
                    queue.add(new Task(t.time + t.interval, t.action, true, t.interval, t.cancelled));
                }
            }
        }

        /**
         * Advance the virtual clock by {@code millis} ms, running all
         * scheduled tasks whose fire time falls within the window.
         * Repeating tasks re-enqueue sharing the same {@code cancelled}
         * flag so {@code Cancellable.cancel()} stops all future firings.
         */

        public void advance(long millis) {
            long target = now + millis;
            while (!queue.isEmpty() && queue.peek().time <= target) {
                Task t = queue.poll();
                if (t.cancelled.get()) continue;
                now = t.time;
                t.action.run();
                if (t.repeating && !t.cancelled.get()) {
                    // Re-enqueue sharing the same cancelled flag so cancel()
                    // on the original Cancellable stops all future firings.
                    queue.add(new Task(t.time + t.interval, t.action, true, t.interval, t.cancelled));
                }
            }
            now = target;
        }

      private record Task(long time, Runnable action, boolean repeating, long interval,
                          AtomicBoolean cancelled) implements Comparable<Task> {

        @Override
        public int compareTo(Task o) {
          int c = Long.compare(this.time, o.time);
          return c != 0 ? c : Integer.compare(System.identityHashCode(this), System.identityHashCode(o));
        }
      }
    }
}
